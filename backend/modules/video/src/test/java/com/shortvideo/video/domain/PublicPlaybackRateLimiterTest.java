package com.shortvideo.video.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class PublicPlaybackRateLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(1);
    private static final String KEY = "playback:public-session:ip:203.0.113.7";

    private final IpRateLimiter counter = mock(IpRateLimiter.class);
    private final PublicPlaybackRateLimiter limiter = new PublicPlaybackRateLimiter(counter, true, 5, WINDOW);

    @Test
    void allowsUpToTheLimitAndRefusesBeyondIt() {
        when(counter.increment(KEY, WINDOW)).thenReturn(5L, 6L);

        assertThatCode(() -> limiter.checkAllowed("203.0.113.7")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.checkAllowed("203.0.113.7"))
                .isInstanceOf(VideoExceptions.PlaybackSessionRateLimited.class);
    }

    @Test
    void doesNotCountWhenSwitchedOff() {
        new PublicPlaybackRateLimiter(counter, false, 5, WINDOW).checkAllowed("203.0.113.7");

        verifyNoInteractions(counter);
    }
}
