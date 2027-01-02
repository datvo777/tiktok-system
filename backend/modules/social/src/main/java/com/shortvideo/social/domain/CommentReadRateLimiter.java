package com.shortvideo.social.domain;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Caps how often one address may read a video's comments, a comment thread, or a comment's replies.
 * All three endpoints are public, so there is no account to count against, and every call checks
 * eligibility and revocation in Postgres before reading the comment rows and their authors.
 *
 * <p>Kept separate from {@link SocialReadRateLimiter} ({@code /counts}) because counts are fetched
 * once per feed card and refetched after every mutation, while comment reads are paged and polled
 * only while a thread is open.
 *
 * <p>The default leaves room for fast paging, open reply threads polling every 15 seconds, and
 * several people behind one address. It is a ceiling for a script, not a pace for a person.
 *
 * <p>Shares {@link IpRateLimiter}'s fixed-window counter, and its fail-open behaviour on a Redis outage.
 */
@Component
public class CommentReadRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(CommentReadRateLimiter.class);
    private static final String PREFIX = "social:comments:ip:";

    private final IpRateLimiter counter;
    private final boolean enabled;
    private final int maxPerWindow;
    private final Duration window;

    public CommentReadRateLimiter(
            IpRateLimiter counter,
            @Value("${shortvideo.social.comment-read-rate-limit.enabled:true}") boolean enabled,
            @Value("${shortvideo.social.comment-read-rate-limit.max-per-window:300}") int maxPerWindow,
            @Value("${shortvideo.social.comment-read-rate-limit.window:1m}") Duration window) {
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
                log.warn("Throttled comment reads from {}", clientIp);
            }
            throw new SocialExceptions.ReadRateLimited(window);
        }
    }
}
