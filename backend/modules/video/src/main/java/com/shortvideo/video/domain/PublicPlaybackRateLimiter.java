package com.shortvideo.video.domain;

import com.shortvideo.shared.security.IpRateLimiter;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Caps how often one address may ask for a public playback session. The endpoint needs no sign-in and
 * every call reads eligibility and revocation state, so without a cap it is free load on the database.
 *
 * <p>The default is far above what a viewer needs (one session per video watched or preloaded, then one
 * every few minutes to renew it), because many viewers can share one address.
 *
 * <p>Shares {@link IpRateLimiter}'s fixed-window counter, and its fail-open behaviour on a Redis outage.
 */
@Component
public class PublicPlaybackRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(PublicPlaybackRateLimiter.class);
    private static final String PREFIX = "playback:public-session:ip:";

    private final IpRateLimiter counter;
    private final boolean enabled;
    private final int maxPerWindow;
    private final Duration window;

    public PublicPlaybackRateLimiter(
            IpRateLimiter counter,
            @Value("${shortvideo.video.public-playback-rate-limit.enabled:true}") boolean enabled,
            @Value("${shortvideo.video.public-playback-rate-limit.max-per-window:600}") int maxPerWindow,
            @Value("${shortvideo.video.public-playback-rate-limit.window:1m}") Duration window) {
        this.counter = counter;
        this.enabled = enabled;
        this.maxPerWindow = maxPerWindow;
        this.window = window;
    }

    /** @throws VideoExceptions.PlaybackSessionRateLimited carrying how long to wait */
    public void checkAllowed(String clientIp) {
        if (!enabled) {
            return;
        }
        long requests = counter.increment(PREFIX + clientIp, window);
        if (requests > maxPerWindow) {
            // Once per window: a flood must not become a flood of log lines.
            if (requests == maxPerWindow + 1L) {
                log.warn("Throttled public playback sessions from {}", clientIp);
            }
            throw new VideoExceptions.PlaybackSessionRateLimited(window);
        }
    }
}
