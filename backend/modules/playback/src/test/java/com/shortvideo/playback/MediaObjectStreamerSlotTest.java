package com.shortvideo.playback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import okhttp3.Headers;
import org.junit.jupiter.api.Test;

/**
 * What a client that reads slowly, or stops, does to the gateway: it keeps a stream slot, the slots
 * in use climb, and past the limit new requests are refused. Each of those has to be visible in the
 * metrics, and the slot has to come back however the stream ends.
 */
class MediaObjectStreamerSlotTest {

    private static final int OBJECT_SIZE = 1000;
    private static final MediaObjectKey KEY = new MediaObjectKey("video-1", 1, "/segment_000.ts", "videos/video-1/1/segment_000.ts");

    private final MinioClient minio = mock(MinioClient.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private MediaObjectStreamer streamerWithLimit(int limit) throws Exception {
        MediaStreamProperties properties = new MediaStreamProperties();
        properties.setMaxConcurrentStreams(limit);
        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn((long) OBJECT_SIZE);
        when(minio.statObject(any(StatObjectArgs.class))).thenReturn(stat);
        when(minio.getObject(any(GetObjectArgs.class))).thenAnswer(call -> new GetObjectResponse(
                Headers.of(), "bucket", "us-east-1", "object", new ByteArrayInputStream(new byte[OBJECT_SIZE])));
        return new MediaObjectStreamer(minio, "bucket", properties, metrics);
    }

    private double inUse() {
        return metrics.get("media.streams.in_use").gauge().value();
    }

    private long holds(String outcome) {
        var timer = metrics.find("media.stream.hold").tag("outcome", outcome).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    void holdsTheSlotUntilTheBodyFinishesThenGivesItBackAndTimesIt() throws Exception {
        MediaObjectStreamer streamer = streamerWithLimit(2);

        var prepared = streamer.prepare(KEY, null);
        assertThat(inUse()).isEqualTo(1);

        prepared.body().writeTo(OutputStream.nullOutputStream());

        assertThat(inUse()).isZero();
        assertThat(holds("completed")).isEqualTo(1);
    }

    /** The client went away or stopped reading: the write fails, and the slot must still come back. */
    @Test
    void givesTheSlotBackWhenTheClientFailsMidStream() throws Exception {
        MediaObjectStreamer streamer = streamerWithLimit(1);
        OutputStream droppedClient = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("Connection reset by peer");
            }
        };

        var prepared = streamer.prepare(KEY, null);
        assertThatThrownBy(() -> prepared.body().writeTo(droppedClient)).isInstanceOf(IOException.class);

        assertThat(inUse()).isZero();
        assertThat(holds("failed")).isEqualTo(1);
    }

    /** A reader that never drains holds its slot, so the next request is refused rather than queued. */
    @Test
    void refusesNewStreamsWhileSlowClientsHoldEverySlotAndAcceptsThemAgainOnceFreed() throws Exception {
        MediaObjectStreamer streamer = streamerWithLimit(1);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch clientReads = new CountDownLatch(1);
        OutputStream slowClient = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                writing.countDown();
                try {
                    clientReads.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        var stalled = streamer.prepare(KEY, null);
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                stalled.body().writeTo(slowClient);
            } catch (IOException ignored) {
                // the stream's outcome is asserted through the metrics
            }
        });
        assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(inUse()).isEqualTo(1);
        assertThatThrownBy(() -> streamer.prepare(KEY, null)).isInstanceOf(MediaStreamsExhaustedException.class);
        assertThat(metrics.get("media.streams.rejected").counter().count()).isEqualTo(1);

        clientReads.countDown();
        writer.join(5000);

        assertThat(inUse()).isZero();
        streamer.prepare(KEY, null).release().run();
    }

    @Test
    void recordsASlotGivenBackBeforeTheBodyRanAsNotStarted() throws Exception {
        MediaObjectStreamer streamer = streamerWithLimit(1);

        var prepared = streamer.prepare(KEY, null);
        prepared.release().run();
        prepared.release().run(); // idempotent: neither frees the slot nor times it twice

        assertThat(inUse()).isZero();
        assertThat(holds("not_started")).isEqualTo(1);
    }

    @Test
    void reportsALimitOfTheConfiguredSize() throws Exception {
        streamerWithLimit(7);

        assertThat(metrics.get("media.streams.limit").gauge().value()).isEqualTo(7);
    }

    @Test
    void answersNotFoundOnlyWhenMinioSaysThereIsNoSuchObject() throws Exception {
        MediaObjectStreamer streamer = streamerWithLimit(1);

        ErrorResponseException noSuchKey = minioError("NoSuchKey");
        when(minio.statObject(any(StatObjectArgs.class))).thenThrow(noSuchKey);
        assertThatThrownBy(() -> streamer.prepare(KEY, null))
                .isInstanceOf(MediaAuthorizationException.ObjectMissing.class);

        // A credentials or policy fault is this deployment's problem, not a missing object.
        ErrorResponseException accessDenied = minioError("AccessDenied");
        when(minio.statObject(any(StatObjectArgs.class))).thenThrow(accessDenied);
        assertThatThrownBy(() -> streamer.prepare(KEY, null)).isInstanceOf(IllegalStateException.class);
        assertThat(inUse()).isZero();
    }

    private static ErrorResponseException minioError(String code) {
        ErrorResponse response = mock(ErrorResponse.class);
        when(response.code()).thenReturn(code);
        ErrorResponseException exception = mock(ErrorResponseException.class);
        when(exception.errorResponse()).thenReturn(response);
        return exception;
    }
}
