package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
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
 * The per-address ceiling on the public comment read endpoints, over HTTP: comments, thread and
 * replies share one counter, past it the answer is 429 with Retry-After, and /counts is untouched.
 */
class CommentsRateLimitIT extends AbstractDatabaseIT {

    private static final int CAP = 5;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortvideo.social.comment-read-rate-limit.max-per-window", () -> String.valueOf(CAP));
        registry.add("shortvideo.social.comment-read-rate-limit.window", () -> "1m");
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;

    @LocalServerPort int port;

    @BeforeEach
    void resetCounter() {
        redis.keys("social:comments:ip:*").forEach(redis::delete);
    }

    @Test
    void anAddressPastTheCeilingIsToldToWaitAcrossCommentReadsWhileCountsIsUntouched() {
        String video = eligibleVideo();
        String comment = topLevelComment(video);

        // Spread the cap across all three public comment endpoints.
        assertThat(rest.getForEntity(url("/api/v1/videos/" + video + "/comments"), String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(url("/api/v1/videos/" + video + "/comments/" + comment), String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(
                                url("/api/v1/videos/" + video + "/comments/" + comment + "/replies"), String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(url("/api/v1/videos/" + video + "/comments"), String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(
                                url("/api/v1/videos/" + video + "/comments/" + comment + "/replies"), String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<String> refusedList =
                rest.getForEntity(url("/api/v1/videos/" + video + "/comments"), String.class);
        ResponseEntity<String> refusedThread =
                rest.getForEntity(url("/api/v1/videos/" + video + "/comments/" + comment), String.class);
        ResponseEntity<String> refusedReplies =
                rest.getForEntity(url("/api/v1/videos/" + video + "/comments/" + comment + "/replies"), String.class);

        assertThat(refusedList.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refusedList.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(refusedThread.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refusedThread.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(refusedReplies.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refusedReplies.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        // Counts uses its own bucket and stays reachable.
        assertThat(rest.getForEntity(url("/api/v1/videos/" + video + "/counts"), String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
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

    private String topLevelComment(String videoId) {
        UUID commentId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO social.comment (
                    comment_id, video_id, account_id, body, created_at, parent_comment_id,
                    mentioned_account_ids, mentioned_handles, by_video_owner)
                VALUES (?, ?, ?, 'hello', ?, NULL, '{}', '{}', false)
                """,
                commentId,
                UUID.fromString(videoId),
                UUID.randomUUID(),
                Timestamp.from(Instant.now()));
        return commentId.toString();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
