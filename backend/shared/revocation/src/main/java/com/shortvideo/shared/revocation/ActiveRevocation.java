package com.shortvideo.shared.revocation;

/** One row of {@code platform.revocation} where {@code active = true} — used to rebuild the Redis cache.
 * Holds the stored strings, so a value this build does not know is still cached as it is. */
public record ActiveRevocation(String subjectType, String subjectId, String sourceType, String reason) {}
