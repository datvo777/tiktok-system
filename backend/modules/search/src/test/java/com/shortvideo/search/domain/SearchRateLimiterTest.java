package com.shortvideo.search.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class SearchRateLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final IpRateLimiter counter = mock(IpRateLimiter.class);

    @Test
    void refusesOnceAnAddressIsOverTheCap() {
        when(counter.increment("search:query:ip:1.2.3.4", WINDOW)).thenReturn(2L, 3L);
        var limiter = new SearchRateLimiter(counter, true, 2, WINDOW);

        assertThatCode(() -> limiter.checkAllowed("1.2.3.4")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.checkAllowed("1.2.3.4")).isInstanceOf(SearchRateLimitedException.class);
    }

    @Test
    void doesNothingWhenSwitchedOff() {
        new SearchRateLimiter(counter, false, 0, WINDOW).checkAllowed("1.2.3.4");

        verifyNoInteractions(counter);
    }
}
