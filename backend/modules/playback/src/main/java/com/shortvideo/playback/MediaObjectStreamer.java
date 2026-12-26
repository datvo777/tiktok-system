package com.shortvideo.playback;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Range-aware, bounded-buffer streaming from MinIO (brief section 8, Rule 19).
 *
 * <p>Never fetches a whole object to slice it: offset and length go straight to
 * MinIO {@code GetObject}. The copy loop uses a fixed-size buffer, never a
 * {@code byte[]} or {@code ByteArrayResource} holding the whole object.
 */
@Component
@EnableConfigurationProperties(MediaStreamProperties.class)
class MediaObjectStreamer {

    private final MinioClient minioClient;
    private final String bucket;
    private final MediaStreamProperties properties;
    private final Semaphore concurrencyLimiter;
    private final MeterRegistry meterRegistry;
    private final Counter rejected;

    MediaObjectStreamer(
            MinioClient minioClient,
            @Value("${shortvideo.minio.bucket}") String bucket,
            MediaStreamProperties properties,
            MeterRegistry meterRegistry) {
        this.minioClient = minioClient;
        this.bucket = bucket;
        this.properties = properties;
        this.concurrencyLimiter = new Semaphore(properties.getMaxConcurrentStreams());
        this.meterRegistry = meterRegistry;

        // What a slow client does to this gateway shows up as slots held, not as errors: the slots in use
        // climb toward the limit, the hold time stretches, and only then do requests start being refused.
        Gauge.builder("media.streams.in_use", this,
                        streamer -> streamer.properties.getMaxConcurrentStreams()
                                - streamer.concurrencyLimiter.availablePermits())
                .description("Media streams currently holding a slot")
                .register(meterRegistry);
        Gauge.builder("media.streams.limit", properties, MediaStreamProperties::getMaxConcurrentStreams)
                .description("Configured limit on concurrent media streams")
                .register(meterRegistry);
        this.rejected = Counter.builder("media.streams.rejected")
                .description("Media requests answered 503 because every stream slot was in use")
                .register(meterRegistry);
    }

    PreparedStream prepare(MediaObjectKey key, String rangeHeader) {
        StatObjectResponse stat;
        try {
            stat = minioClient.statObject(
                    StatObjectArgs.builder().bucket(bucket).object(key.objectKey()).build());
        } catch (ErrorResponseException e) {
            // Only "there is no such object" is a 404. An access-denied or bad-credentials answer from
            // MinIO is this deployment's fault, and calling it a missing object hides it from whoever is
            // looking for why every segment is "not found".
            String code = e.errorResponse().code();
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code)) {
                throw new MediaAuthorizationException.ObjectMissing("No such object");
            }
            throw new IllegalStateException("Failed to stat media object", e);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to stat media object", e);
        }

        long totalSize = stat.size();
        Range range = parseRange(rangeHeader, totalSize);
        if (range instanceof Range.Unsatisfiable) {
            // RFC 9110 §15.5.17: a syntactically valid range that cannot be met gets
            // 416 plus the object's true size, not a silent 200 with the whole body.
            throw new MediaRangeNotSatisfiableException(totalSize);
        }

        boolean partial = range instanceof Range.Satisfiable;
        long offset = partial ? ((Range.Satisfiable) range).start() : 0;
        long length = partial ? ((Range.Satisfiable) range).length() : totalSize;

        // Acquired here, before the controller builds the response, so exhaustion
        // becomes a 503 the client can act on. Acquiring inside the body ran after
        // the status line and Content-Length were already committed, so an
        // overloaded gateway answered "200, here are N bytes" and then delivered
        // fewer — which hls.js reads as a corrupt segment and retries, adding load
        // to a gateway that was already saturated.
        if (!concurrencyLimiter.tryAcquire()) {
            rejected.increment();
            throw new MediaStreamsExhaustedException("Too many concurrent media streams");
        }
        long acquiredAtNanos = System.nanoTime();
        // How the slot's holder ended: the body sets it, and a slot given back by the caller before the
        // body ever ran keeps "not_started".
        AtomicReference<String> outcome = new AtomicReference<>("not_started");

        // The slot is held from here until the body finishes, but the body only runs if the caller gets
        // as far as returning the response. Idempotent so the body and the caller's failure path can both
        // call it without freeing the slot twice.
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                concurrencyLimiter.release();
                Timer.builder("media.stream.hold")
                        .description("How long a media stream held its slot, from taking it to giving it back")
                        .publishPercentileHistogram()
                        .tag("outcome", outcome.get())
                        .register(meterRegistry)
                        .record(System.nanoTime() - acquiredAtNanos, TimeUnit.NANOSECONDS);
            }
        };
        StreamingResponseBody body = out -> {
            outcome.set("failed");
            try {
                streamRange(key.objectKey(), offset, length, out);
                outcome.set("completed");
            } finally {
                release.run();
            }
        };
        String contentRange = partial ? "bytes " + offset + "-" + (offset + length - 1) + "/" + totalSize : null;
        return new PreparedStream(body, length, partial, contentRange, release);
    }

    private void streamRange(String objectKey, long offset, long length, OutputStream out) throws IOException {
        try (GetObjectResponse object = minioClient.getObject(GetObjectArgs.builder()
                .bucket(bucket)
                .object(objectKey)
                .offset(offset)
                .length(length)
                .build())) {
            byte[] buffer = new byte[properties.getStreamBufferBytes()];
            int read;
            while ((read = object.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to stream media object " + objectKey, e);
        }
    }

    /**
     * Supports "bytes=start-end", "bytes=start-", and the "bytes=-suffixLength"
     * forms. Single range only.
     *
     * <p>Three outcomes, kept distinct: {@link Range.Ignored} for a header this
     * gateway does not parse (respond 200 with the whole object), {@link
     * Range.Unsatisfiable} for a well-formed range outside the object (respond 416),
     * and {@link Range.Satisfiable}. Collapsing the first two onto {@code null}
     * meant an unsatisfiable range silently returned the entire object.
     */
    Range parseRange(String header, long totalSize) {
        if (header == null || !header.startsWith("bytes=")) {
            return Range.IGNORED;
        }
        String spec = header.substring("bytes=".length()).split(",", 2)[0].trim();
        String[] parts = spec.split("-", 2);
        if (parts.length != 2) {
            return Range.IGNORED;
        }
        try {
            if (parts[0].isEmpty()) {
                long suffixLength = Long.parseLong(parts[1]);
                // "bytes=-0" asks for the last zero bytes, and "bytes=--5" parses as
                // a suffix of -5. Both used to produce start > end, hence a negative
                // Content-Length and a MinIO argument error thrown mid-response.
                if (suffixLength <= 0) {
                    return Range.UNSATISFIABLE;
                }
                if (totalSize == 0) {
                    return Range.UNSATISFIABLE;
                }
                long start = Math.max(0, totalSize - suffixLength);
                return new Range.Satisfiable(start, totalSize - 1);
            }
            long start = Long.parseLong(parts[0]);
            long end = parts[1].isEmpty() ? totalSize - 1 : Long.parseLong(parts[1]);
            if (start < 0 || end < start) {
                return Range.IGNORED; // malformed rather than merely unmeetable
            }
            if (start >= totalSize) {
                return Range.UNSATISFIABLE;
            }
            return new Range.Satisfiable(start, Math.min(end, totalSize - 1));
        } catch (NumberFormatException e) {
            return Range.IGNORED;
        }
    }

    /** The three ways a Range header can resolve. */
    sealed interface Range {
        Range IGNORED = new Ignored();
        Range UNSATISFIABLE = new Unsatisfiable();

        record Ignored() implements Range {}

        record Unsatisfiable() implements Range {}

        record Satisfiable(long start, long end) implements Range {
            long length() {
                return end - start + 1;
            }
        }
    }

    /**
     * @param release gives back the concurrency slot taken by {@code prepare}; the body does it when it
     *     finishes, so a caller that fails before returning the body must call it instead
     */
    record PreparedStream(
            StreamingResponseBody body, long contentLength, boolean partial, String contentRange, Runnable release) {}
}
