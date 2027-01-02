package com.shortvideo.social.domain;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Caps how often one address may ask for a video's counts. The endpoint is public, so there is no
 * account to count against, and every call costs an eligibility lookup and a read of the totals.
 *
 * <p>The client asks once per card it shows, a feed page shows several at once, and it asks again
 * after each like, comment or share, so the default leaves room for fast scrolling and for several
 * people behind one address. It is a ceiling for a script, not a pace for a person.
 *
 * <p>No cache sits behind this on purpose. The client refetches the counts straight after a like to
 * replace its optimistic number, and a cached answer would put the old number back for as long as
 * it lived. The totals are lookups of a few rows; what needed bounding was how often they are asked
 * for.
 *
 * <p>Shares {@link IpRateLimiter}'s fixed-window counter, and its fail-open behaviour on a Redis outage.
 */
@Component
public class SocialReadRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(SocialReadRateLimiter.class);
    private static final String PREFIX = "social:counts:ip:";

    private final IpRateLimiter counter;
    private final boolean enabled;
    private final int maxPerWindow;
    private final Duration window;

    public SocialReadRateLimiter(
            IpRateLimiter counter,
            @Value("${shortvideo.social.read-rate-limit.enabled:true}") boolean enabled,
            @Value("${shortvideo.social.read-rate-limit.max-per-window:600}") int maxPerWindow,
            @Value("${shortvideo.social.read-rate-limit.window:1m}") Duration window) {
        this.counter = counter;
        this.enabled = enabled;
        this.maxPerWindow = maxPerWindow;
        this.window = window;
    }

    /** @throws SocialExceptions.ReadRateLimited carrying how long to wait */
    public void checkAllowed(String clientIp) {
        if (!enabled) {
            return;
        }
        long requests = counter.increment(PREFIX + clientIp, window);
        if (requests > maxPerWindow) {
            // Once per window: a flood must not become a flood of log lines.
            if (requests == maxPerWindow + 1L) {
                log.warn("Throttled counts reads from {}", clientIp);
            }
            throw new SocialExceptions.ReadRateLimited(window);
        }
    }
}
