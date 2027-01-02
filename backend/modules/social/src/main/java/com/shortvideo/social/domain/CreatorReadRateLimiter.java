package com.shortvideo.social.domain;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Caps how often one address may read a creator's public profile. The endpoint needs no sign-in
 * and every call queries the account record and the follower/following counts.
 *
 * <p>Kept separate from {@link SocialReadRateLimiter} ({@code /counts}) and
 * {@link CommentReadRateLimiter} ({@code /comments}) so one busy feature cannot exhaust another's
 * budget. The default matches {@link SocialReadRateLimiter} because feed cards may request both
 * counts and creator profiles while scrolling.
 *
 * <p>Shares {@link IpRateLimiter}'s fixed-window counter, and its fail-open behaviour on a Redis outage.
 */
@Component
public class CreatorReadRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(CreatorReadRateLimiter.class);
    private static final String PREFIX = "social:creators:ip:";

    private final IpRateLimiter counter;
    private final boolean enabled;
    private final int maxPerWindow;
    private final Duration window;

    public CreatorReadRateLimiter(
            IpRateLimiter counter,
            @Value("${shortvideo.social.creator-read-rate-limit.enabled:true}") boolean enabled,
            @Value("${shortvideo.social.creator-read-rate-limit.max-per-window:600}") int maxPerWindow,
            @Value("${shortvideo.social.creator-read-rate-limit.window:1m}") Duration window) {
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
                log.warn("Throttled creator profile reads from {}", clientIp);
            }
            throw new SocialExceptions.ReadRateLimited(window);
        }
    }
}
