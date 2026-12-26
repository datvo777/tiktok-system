package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.eligibility.api.EligibilityCorrector;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * {@code GET /api/v1/videos/{id}/counts} over HTTP, against real PostgreSQL: who it answers, what it
 * says to a signed-out caller and to a signed-in one, and what it does with a credential that is no
 * longer good. The route is public, so none of this is held back by a sign-in.
 */
class VideoCountsEndpointIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortvideo.login-rate-limit.enabled", () -> "false");
        registry.add("shortvideo.social.write-rate-limit.enabled", () -> "false");
        registry.add("shortvideo.social.comment-rate-limit.enabled", () -> "false");
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired EligibilityCorrector projector;

    @LocalServerPort int port;

    private HttpHeaders liker;
    private HttpHeaders bystander;

    @BeforeEach
    void signIn() {
        redis.keys("login:*").forEach(redis::delete);
        redis.keys("register:*").forEach(redis::delete);
        liker = signedInAccount();
        bystander = signedInAccount();
    }

    @Test
    void aVideoThatDoesNotExistIsNotFound() {
        assertThat(counts(UUID.randomUUID().toString(), null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aVideoThatIsNotEligibleIsNotFoundWhoeverAsks() {
        String video = eligibleVideo(UUID.randomUUID().toString());
        jdbc.update("UPDATE eligibility.video_eligibility SET is_video_eligible = false WHERE video_id = ?", video);

        assertThat(counts(video, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(counts(video, liker).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aVideoWhoseCreatorIsSuspendedIsNotFoundAndComesBackWithThem() {
        String creator = UUID.randomUUID().toString();
        projector.correctAccount(creator, "ACTIVE", 1);
        String video = eligibleVideo(creator);
        assertThat(counts(video, null).getStatusCode()).isEqualTo(HttpStatus.OK);

        projector.correctAccount(creator, "SUSPENDED", 2);
        assertThat(counts(video, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        projector.correctAccount(creator, "ACTIVE", 3);
        assertThat(counts(video, null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void aSignedOutCallerSeesTheTotalsAndHasNotLiked() {
        String video = eligibleVideo(UUID.randomUUID().toString());
        like(video, liker);
        comment(video, bystander, "nice");

        Map<?, ?> body = counts(video, null).getBody();

        assertThat(number(body, "likeCount")).isEqualTo(1);
        assertThat(number(body, "commentCount")).isEqualTo(1);
        assertThat(number(body, "shareCount")).isZero();
        assertThat(number(body, "viewCount")).isZero();
        assertThat(body.get("liked")).isEqualTo(false);
    }

    @Test
    void likedIsAboutTheCallerAndTheTotalsAreTheSameForEveryone() {
        String video = eligibleVideo(UUID.randomUUID().toString());
        like(video, liker);

        Map<?, ?> forLiker = counts(video, liker).getBody();
        Map<?, ?> forBystander = counts(video, bystander).getBody();
        Map<?, ?> forGuest = counts(video, null).getBody();

        assertThat(forLiker.get("liked")).isEqualTo(true);
        assertThat(forBystander.get("liked")).isEqualTo(false);
        assertThat(forGuest.get("liked")).isEqualTo(false);
        assertThat(number(forLiker, "likeCount")).isEqualTo(1);
        assertThat(number(forBystander, "likeCount")).isEqualTo(1);
        assertThat(number(forGuest, "likeCount")).isEqualTo(1);
    }

    @Test
    void aLikeIsInTheNextAnswerAndUnlikingTakesItOut() {
        String video = eligibleVideo(UUID.randomUUID().toString());

        like(video, liker);
        Map<?, ?> afterLike = counts(video, liker).getBody();
        assertThat(number(afterLike, "likeCount")).isEqualTo(1);
        assertThat(afterLike.get("liked")).isEqualTo(true);

        rest.exchange(url("/api/v1/videos/" + video + "/likes"), HttpMethod.DELETE, new HttpEntity<>(liker), Void.class);
        Map<?, ?> afterUnlike = counts(video, liker).getBody();
        assertThat(number(afterUnlike, "likeCount")).isZero();
        assertThat(afterUnlike.get("liked")).isEqualTo(false);
    }

    /**
     * Not an error: the route is public, so a token that no longer works is read as no token. The
     * viewer's own like shows as not liked, and the client has to tell a signed-out visitor from a
     * dead session some other way (any write answers 401).
     */
    @Test
    void aCredentialThatNoLongerWorksIsReadAsASignedOutCaller() {
        String video = eligibleVideo(UUID.randomUUID().toString());
        like(video, liker);
        HttpHeaders dead = new HttpHeaders();
        dead.setBearerAuth("not-a-token");

        ResponseEntity<Map> response = counts(video, dead);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("liked")).isEqualTo(false);
        assertThat(number(response.getBody(), "likeCount")).isEqualTo(1);
        // The same credential on a write is refused, which is how a client learns the session is gone.
        assertThat(rest.exchange(
                                url("/api/v1/videos/" + video + "/likes"),
                                HttpMethod.POST,
                                new HttpEntity<>(dead),
                                Void.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private HttpHeaders signedInAccount() {
        String email = "viewer-" + UUID.randomUUID() + "@example.com";
        HttpHeaders json = new HttpHeaders();
        json.setContentType(MediaType.APPLICATION_JSON);
        rest.exchange(
                url("/api/v1/accounts"),
                HttpMethod.POST,
                new HttpEntity<>(Map.of("email", email, "password", "correct-horse-battery", "displayName", "Viewer"), json),
                Map.class);
        Map<?, ?> login = rest.exchange(
                        url("/api/v1/auth/login"),
                        HttpMethod.POST,
                        new HttpEntity<>(Map.of("email", email, "password", "correct-horse-battery"), json),
                        Map.class)
                .getBody();
        HttpHeaders auth = new HttpHeaders();
        auth.setBearerAuth((String) login.get("token"));
        auth.setContentType(MediaType.APPLICATION_JSON);
        return auth;
    }

    private void like(String video, HttpHeaders as) {
        ResponseEntity<Void> response = rest.exchange(
                url("/api/v1/videos/" + video + "/likes"), HttpMethod.POST, new HttpEntity<>(as), Void.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    private void comment(String video, HttpHeaders as, String body) {
        ResponseEntity<Map> response = rest.exchange(
                url("/api/v1/videos/" + video + "/comments"),
                HttpMethod.POST,
                new HttpEntity<>(Map.of("body", body), as),
                Map.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
    }

    private ResponseEntity<Map> counts(String video, HttpHeaders as) {
        return rest.exchange(
                url("/api/v1/videos/" + video + "/counts"),
                HttpMethod.GET,
                as == null ? HttpEntity.EMPTY : new HttpEntity<>(as),
                Map.class);
    }

    private static long number(Map<?, ?> body, String field) {
        return ((Number) body.get(field)).longValue();
    }

    private String eligibleVideo(String creatorId) {
        String videoId = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO eligibility.account_eligibility (account_id, account_state, is_account_eligible,"
                        + " source_version, updated_at) VALUES (?, 'ACTIVE', true, 1, now())"
                        + " ON CONFLICT (account_id) DO NOTHING",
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
