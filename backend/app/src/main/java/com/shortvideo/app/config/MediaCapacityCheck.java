package com.shortvideo.app.config;

import com.shortvideo.playback.MediaStreamProperties;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when the object-store client cannot carry the media streams the gateway allows.
 *
 * <p>Every stream holds one OkHttp request for as long as the client keeps reading, and the same
 * dispatcher also runs the {@code stat} in front of each media request, the completion of uploads and
 * the cleanup jobs. The two limits are separate settings, so one can be raised without the other, and a
 * client allowed fewer requests than the gateway allows streams does not fail: the surplus streams wait
 * in the dispatcher's queue, where the read timeout has not started and nothing is reported.
 */
@Component
class MediaCapacityCheck {

    /** Requests the object-store client needs on top of one per stream: stats, upload completion, cleanup. */
    static final int HEADROOM = 8;

    MediaCapacityCheck(MinioConfig.MinioProperties minio, MediaStreamProperties media) {
        validate(minio.getMaxConcurrentRequests(), media.getMaxConcurrentStreams());
    }

    static void validate(int maxConcurrentRequests, int maxConcurrentStreams) {
        int required = maxConcurrentStreams + HEADROOM;
        if (maxConcurrentRequests < required) {
            throw new IllegalStateException("shortvideo.minio.max-concurrent-requests (MINIO_MAX_CONCURRENT_REQUESTS="
                    + maxConcurrentRequests + ") must be at least shortvideo.media.max-concurrent-streams "
                    + "(MEDIA_MAX_CONCURRENT_STREAMS=" + maxConcurrentStreams + ") plus " + HEADROOM
                    + " for stat, upload and cleanup calls, i.e. " + required
                    + "; otherwise streams queue unseen inside the object-store client");
        }
    }
}
