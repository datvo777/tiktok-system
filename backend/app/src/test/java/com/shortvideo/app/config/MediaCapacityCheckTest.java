package com.shortvideo.app.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shortvideo.playback.MediaStreamProperties;
import org.junit.jupiter.api.Test;

class MediaCapacityCheckTest {

    @Test
    void theShippedDefaultsAreAccepted() {
        assertThatCode(() -> new MediaCapacityCheck(
                        new MinioConfig.MinioProperties(), new MediaStreamProperties()))
                .doesNotThrowAnyException();
    }

    @Test
    void acceptsExactlyTheStreamsPlusHeadroom() {
        assertThatCode(() -> MediaCapacityCheck.validate(32 + MediaCapacityCheck.HEADROOM, 32))
                .doesNotThrowAnyException();
    }

    @Test
    void refusesAnObjectStoreClientSmallerThanTheStreamsItMustCarry() {
        assertThatThrownBy(() -> MediaCapacityCheck.validate(32 + MediaCapacityCheck.HEADROOM - 1, 32))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MINIO_MAX_CONCURRENT_REQUESTS")
                .hasMessageContaining("MEDIA_MAX_CONCURRENT_STREAMS");
    }

    @Test
    void raisingTheStreamLimitAloneIsCaught() {
        assertThatThrownBy(() -> MediaCapacityCheck.validate(64, 64)).isInstanceOf(IllegalStateException.class);
    }
}
