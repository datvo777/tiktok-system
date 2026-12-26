package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The per-address ceiling on the public counts endpoint, over HTTP: past it the answer is 429 with a
 * Retry-After and nothing else is read, and the endpoint is the only thing it covers.
 */
class CountsRateLimitIT extends AbstractDatabaseIT {

    private static final int CAP = 5;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortvideo.social.read-rate-limit.max-per-window", () -> String.valueOf(CAP));
        registry.add("shortvideo.social.read-rate-limit.window", () -> "1m");
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;

    @LocalServerPort int port;

    @BeforeEach
    void resetCounter() {
        redis.keys("social:counts:ip:*").forEach(redis::delete);
    }

    @Test
    void anAddressPastTheCeilingIsToldToWaitAndTheRestOfTheApiIsUntouched() {
        String video = eligibleVideo();

        for (int i = 0; i < CAP; i++) {
            assertThat(counts(video).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<String> refused = counts(video);

        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        // Another public read from the same address is not caught by it.
        assertThat(rest.getForEntity(url("/api/v1/videos/" + video + "/comments"), String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> counts(String video) {
        return rest.getForEntity(url("/api/v1/videos/" + video + "/counts"), String.class);
    }

    private String eligibleVideo() {
        String videoId = UUID.randomUUID().toString();
        String creatorId = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO eligibility.account_eligibility (account_id, account_state, is_account_eligible,"
                        + " source_version, updated_at) VALUES (?, 'ACTIVE', true, 1, now())",
                creatorId);
        jdbc.update(
                """
                INSERT INTO eligibility.video_eligibility (
                    video_id, creator_id, processing_state, durability_state, asset_lifecycle_state,
                    legal_serving_state, moderation_state, publication_state, publication_intent_requested,
                    is_video_eligible, processing_version_source, moderation_version_source,
                    publication_version_source, updated_at)
                VALUES (?, ?, 'READY', 'DURABLE', 'ACTIVE', 'CLEAR', 'APPROVED', 'PUBLISHED', true,
                    true, 1, 1, 1, now())
                """,
                videoId,
                creatorId);
        return videoId;
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
