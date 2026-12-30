package com.shortvideo.shared.revocation;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis deny-only acceleration for revocation (brief section 16, Rule 12).
 *
 * <p>One hash per subject, one field per restrictive source
 * ({@code revocation:video:{videoId}}, {@code revocation:account:{accountId}}).
 * Field presence means active; a permissive change removes only its own field
 * (never the whole key) so other active sources on the same subject survive.
 *
 * <p>Absence of a key, or of Redis itself, is never treated as permission — callers
 * use {@link #isDenied} only as a fast deny path and always fall back to the
 * durable PostgreSQL record before allowing anything.
 */
@Component
public class RevocationCache {

    private static final Logger log = LoggerFactory.getLogger(RevocationCache.class);

    private final StringRedisTemplate redis;
    private final Counter putErrors;
    private final Counter clearErrors;
    private final Counter reconcileErrors;
    private final Counter deleteErrors;

    public RevocationCache(StringRedisTemplate redis, MeterRegistry meters) {
        this.redis = redis;
        this.putErrors = writeErrors(meters, "put");
        this.clearErrors = writeErrors(meters, "clear");
        this.reconcileErrors = writeErrors(meters, "reconcile");
        this.deleteErrors = writeErrors(meters, "delete");
    }

    private static Counter writeErrors(MeterRegistry meters, String operation) {
        return Counter.builder("revocation.cache.write.errors")
                .description("Failed Redis writes to the revocation acceleration cache")
                .tag("operation", operation)
                .register(meters);
    }

    /** @return true only when Redis is reachable and reports an active restriction. */
    public boolean isDenied(RevocationSubject subjectType, String subjectId) {
        try {
            Long size = redis.opsForHash().size(key(subjectType.name(), subjectId));
            return size != null && size > 0;
        } catch (RuntimeException e) {
            // Redis is an acceleration path only: an outage here is not a deny
            // signal, it just skips straight to the durable check.
            return false;
        }
    }

    /** The restrictive sources Redis reports as active; empty when there are none or Redis cannot answer. */
    public Set<RevocationSource> activeSources(RevocationSubject subjectType, String subjectId) {
        try {
            Set<Object> fields = redis.opsForHash().keys(key(subjectType.name(), subjectId));
            return fields.stream().map(field -> RevocationSource.fromStoredValue(field.toString())).collect(java.util.stream.Collectors.toUnmodifiableSet());
        } catch (RuntimeException e) {
            // As in isDenied: an outage is not a deny signal, it just leaves the durable check to decide.
            return Set.of();
        }
    }

    void putActive(String subjectType, String subjectId, String sourceType, String reason) {
        try {
            redis.opsForHash().put(key(subjectType, subjectId), sourceType, reason == null ? "revoked" : reason);
        } catch (RuntimeException e) {
            putErrors.increment();
            // Best-effort: the durable record is authoritative and will be found
            // on the next read even if this cache write failed.
            log.warn("Could not cache the {} revocation of {} {}; the rebuild will repair it: {}",
                    sourceType, subjectType, subjectId, e.toString());
        }
    }

    void clearField(String subjectType, String subjectId, String sourceType) {
        try {
            redis.opsForHash().delete(key(subjectType, subjectId), sourceType);
        } catch (RuntimeException e) {
            clearErrors.increment();
            // Same reasoning as putActive: durable state is authoritative. Until the reconcile pass
            // removes the stale field, the subject stays denied by the cache, so say so.
            log.warn("Could not clear the {} revocation of {} {} from the cache; the reconcile pass will remove it: {}",
                    sourceType, subjectType, subjectId, e.toString());
        }
    }

    /**
     * Removes any Redis field not present in {@code authoritative} for this
     * subject — a stray field means a permissive change's cache update was lost
     * (e.g. a crash between the durable clear and the best-effort Redis write).
     * PostgreSQL is authoritative, so the fix is always "make Redis match it."
     *
     * @return the number of stray fields removed (brief section 20, Milestone 5 drift check)
     */
    int reconcileSubject(String subjectType, String subjectId, Set<String> authoritativeSourceTypes) {
        try {
            String key = key(subjectType, subjectId);
            Set<Object> cachedFields = redis.opsForHash().keys(key);
            int removed = 0;
            for (Object field : cachedFields) {
                if (!authoritativeSourceTypes.contains(field.toString())) {
                    redis.opsForHash().delete(key, field);
                    removed++;
                }
            }
            return removed;
        } catch (RuntimeException e) {
            reconcileErrors.increment();
            log.warn("Could not reconcile cached revocations for {} {}: {}",
                    subjectType, subjectId, e.toString());
            return 0; // best-effort; the next rebuild pass tries again
        }
    }

    /**
     * Walks every cached subject key in batches, so a rebuild can find stray subjects with no active
     * revocation left at all. SCAN rather than KEYS: KEYS is one blocking command over the whole
     * keyspace, which stalls every other Redis user (the revocation check on each request included)
     * for as long as it runs. A key can appear in two batches, and the walk stops quietly if Redis
     * becomes unreachable; the next rebuild tries again.
     */
    void forEachCachedSubjectKeyBatch(int batchSize, Consumer<List<String>> batch) {
        ScanOptions options = ScanOptions.scanOptions().match("revocation:*").count(batchSize).build();
        try (Cursor<String> cursor = redis.scan(options)) {
            List<String> keys = new ArrayList<>(batchSize);
            while (cursor.hasNext()) {
                keys.add(cursor.next());
                if (keys.size() >= batchSize) {
                    batch.accept(keys);
                    keys = new ArrayList<>(batchSize);
                }
            }
            if (!keys.isEmpty()) {
                batch.accept(keys);
            }
        } catch (RuntimeException e) {
            // Best-effort like every other cache operation: durable state stays authoritative.
        }
    }

    void deleteWholeKey(String cacheKey) {
        try {
            redis.delete(cacheKey);
        } catch (RuntimeException e) {
            deleteErrors.increment();
            log.warn("Could not delete stray revocation cache key {}: {}", cacheKey, e.toString());
        }
    }

    Map.Entry<String, String> parseKey(String cacheKey) {
        String[] parts = cacheKey.split(":", 3);
        return Map.entry(parts[1].toUpperCase(java.util.Locale.ROOT), parts[2]);
    }

    private String key(String subjectType, String subjectId) {
        return "revocation:" + subjectType.toLowerCase(java.util.Locale.ROOT) + ":" + subjectId;
    }
}
