package com.shortvideo.app;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;

/**
 * Points an integration test at a Redis, so that none of them depends on one happening to run on
 * the machine.
 *
 * <p>Redis here holds copies of what PostgreSQL records, so the rule is one Redis per database:
 * tests on the shared {@link TestDatabase} use the shared one from {@link #register}, and a test
 * that starts a database of its own starts a Redis of its own ({@link #newContainer}). Sharing one
 * between databases would let the cache rebuild of one application drop the keys of another.
 *
 * <p>As with the database, Testcontainers is the default, and {@code TEST_REDIS_HOST} (with
 * {@code TEST_REDIS_PORT}, 6379 if unset) uses an existing server instead. Point it at a scratch
 * one: the tests delete keys and write freely.
 */
public final class TestRedis {

    private static final String HOST_ENV = "TEST_REDIS_HOST";
    private static final String PORT_ENV = "TEST_REDIS_PORT";
    private static final int PORT = 6379;

    private static GenericContainer<?> shared;

    /**
     * Points at the shared Redis. It sets the placeholders the application's own configuration
     * reads, not {@code spring.data.redis.*}, so that a subclass which sets those for a Redis of its
     * own wins whatever order the {@code @DynamicPropertySource} methods run in.
     */
    public static void register(DynamicPropertyRegistry registry) {
        String host = System.getenv(HOST_ENV);
        if (host != null && !host.isBlank()) {
            registry.add("REDIS_HOST", () -> host);
            registry.add("REDIS_PORT", TestRedis::externalPort);
            return;
        }
        registry.add("REDIS_HOST", () -> shared().getHost());
        registry.add("REDIS_PORT", () -> shared().getMappedPort(PORT));
    }

    /** Points at {@code redis}, which the caller starts and stops. */
    static void register(DynamicPropertyRegistry registry, GenericContainer<?> redis) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(PORT));
    }

    @SuppressWarnings("resource")
    static GenericContainer<?> newContainer() {
        return new GenericContainer<>("redis:7.4.2-alpine").withExposedPorts(PORT);
    }

    private static synchronized GenericContainer<?> shared() {
        if (shared == null) {
            shared = newContainer();
            shared.start();
        }
        return shared;
    }

    private static String externalPort() {
        String port = System.getenv(PORT_ENV);
        return port == null || port.isBlank() ? String.valueOf(PORT) : port;
    }

    private TestRedis() {}
}
