package com.shortvideo.social.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class CommentReadRateLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final IpRateLimiter counter = mock(IpRateLimiter.class);

    @Test
    void refusesOnceAnAddressIsOverTheCapAndSaysHowLongToWait() {
        when(counter.increment("social:comments:ip:1.2.3.4", WINDOW)).thenReturn(2L, 3L);
        var limiter = new CommentReadRateLimiter(counter, true, 2, WINDOW);

        assertThatCode(() -> limiter.checkAllowed("1.2.3.4")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.checkAllowed("1.2.3.4"))
                .isInstanceOfSatisfying(
                        SocialExceptions.ReadRateLimited.class, e -> assertThat(e.retryAfter()).isEqualTo(WINDOW));
    }

    @Test
    void anAddressAtTheCapIsStillAllowed() {
        when(counter.increment("social:comments:ip:1.2.3.4", WINDOW)).thenReturn(2L);

        assertThatCode(() -> new CommentReadRateLimiter(counter, true, 2, WINDOW).checkAllowed("1.2.3.4"))
                .doesNotThrowAnyException();
    }

    @Test
    void addressesAreCountedApart() {
        when(counter.increment("social:comments:ip:1.2.3.4", WINDOW)).thenReturn(3L);
        when(counter.increment("social:comments:ip:5.6.7.8", WINDOW)).thenReturn(1L);
        var limiter = new CommentReadRateLimiter(counter, true, 2, WINDOW);

        assertThatThrownBy(() -> limiter.checkAllowed("1.2.3.4")).isInstanceOf(SocialExceptions.ReadRateLimited.class);
        assertThatCode(() -> limiter.checkAllowed("5.6.7.8")).doesNotThrowAnyException();
    }

    @Test
    void doesNothingWhenSwitchedOff() {
        new CommentReadRateLimiter(counter, false, 0, WINDOW).checkAllowed("1.2.3.4");

        verifyNoInteractions(counter);
    }
}
