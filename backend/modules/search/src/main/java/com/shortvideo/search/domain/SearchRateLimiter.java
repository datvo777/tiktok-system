package com.shortvideo.search.domain;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Caps how often one address may query the index, across search and creator video lists. Both need
 * no sign-in and every call reaches OpenSearch.
 *
 * <p>The default leaves room for search-as-you-type from several people sharing one address.
 *
 * <p>Shares {@link IpRateLimiter}'s fixed-window counter, and its fail-open behaviour on a Redis outage.
 */
@Component
public class SearchRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(SearchRateLimiter.class);
    private static final String PREFIX = "search:query:ip:";

    private final IpRateLimiter counter;
    private final boolean enabled;
    private final int maxPerWindow;
    private final Duration window;

    public SearchRateLimiter(
            IpRateLimiter counter,
            @Value("${shortvideo.search.rate-limit.enabled:true}") boolean enabled,
            @Value("${shortvideo.search.rate-limit.max-per-window:300}") int maxPerWindow,
            @Value("${shortvideo.search.rate-limit.window:1m}") Duration window) {
        this.counter = counter;
        this.enabled = enabled;
        this.maxPerWindow = maxPerWindow;
        this.window = window;
    }

    /** @throws SearchRateLimitedException carrying how long to wait */
    public void checkAllowed(String clientIp) {
        if (!enabled) {
            return;
        }
        long requests = counter.increment(PREFIX + clientIp, window);
        if (requests > maxPerWindow) {
            // Once per window: a flood must not become a flood of log lines.
            if (requests == maxPerWindow + 1L) {
                log.warn("Throttled search queries from {}", clientIp);
            }
            throw new SearchRateLimitedException(window);
        }
    }
}
