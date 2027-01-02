package com.shortvideo.shared.revocation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis writes are best-effort so PostgreSQL stays authoritative; these counters are
 * how Prometheus sees that the cache fell out of step before drift builds up.
 */
class RevocationCacheMetricsTest {

    @SuppressWarnings("unchecked")
    @Test
    void failedWritesIncrementTheirPerOperationCountersAndStartAtZero() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RevocationCache cache = new RevocationCache(redis, meters);

        for (String op : Set.of("put", "clear", "reconcile", "delete")) {
            assertThat(count(meters, op)).as("initial %s count", op).isZero();
        }

        RedisConnectionFailureException down = new RedisConnectionFailureException("down");
        doThrow(down).when(hashes).put(anyString(), any(), any());
        doThrow(down).when(hashes).delete(anyString(), any());
        when(hashes.keys(anyString())).thenThrow(down);
        doThrow(down).when(redis).delete(anyString());

        cache.putActive("ACCOUNT", "a1", "ACCOUNT", "spam");
        cache.clearField("ACCOUNT", "a1", "ACCOUNT");
        assertThat(cache.reconcileSubject("ACCOUNT", "a1", Set.of())).isZero();
        cache.deleteWholeKey("revocation:account:a1");

        assertThat(count(meters, "put")).isEqualTo(1);
        assertThat(count(meters, "clear")).isEqualTo(1);
        assertThat(count(meters, "reconcile")).isEqualTo(1);
        assertThat(count(meters, "delete")).isEqualTo(1);
    }

    private static double count(SimpleMeterRegistry meters, String operation) {
        return meters.get("revocation.cache.write.errors")
                .tag("operation", operation)
                .counter()
                .count();
    }
}
