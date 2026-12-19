package com.shortvideo.search.domain;

import java.time.Duration;

/** One address queried the index too often; answered as 429. */
public class SearchRateLimitedException extends RuntimeException {

    private final Duration retryAfter;

    public SearchRateLimitedException(Duration retryAfter) {
        super("Too many search requests");
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
