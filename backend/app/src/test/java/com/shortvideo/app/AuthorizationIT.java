package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.search.domain.SearchIndexService;
import com.shortvideo.shared.security.JwtService;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Negative authorization and error-contract coverage.
 *
 * <p>Written because the audit found this whole dimension untested: nothing
 * asserted what happens to a caller who is authenticated but not entitled, or to a
 * request that is malformed rather than unauthorized. Those are the paths where a
 * mistake is invisible in normal use — a wrong status code still refuses the
 * request, so nothing looks broken until a client tries to branch on it.
 *
 * <p>Each test names the status it expects and why, so a future change that
 * regresses one produces a failure that explains itself.
 */
class AuthorizationIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        // The rate limiter would otherwise throttle the repeated logins these
        // tests perform. Its own behaviour is covered by LoginRateLimiterIT.
        registry.add("shortvideo.login-rate-limit.enabled", () -> "false");
        registry.add("shortvideo.metrics.scrape-token", () -> SCRAPE_TOKEN);
        // Spring Boot turns metric exporters off under @SpringBootTest; without this the
        // endpoint exists but answers 404, which would hide whether authorization let us in.
        registry.add("management.prometheus.metrics.export.enabled", () -> "true");
    }

    private static final String SCRAPE_TOKEN = "it-metrics-scrape-token-0123456789abcdef";

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    JwtService jwtService;

    /** No OpenSearch runs here, and what this class asks of search is only who may call it. */
    @MockitoBean
    SearchIndexService searchIndex;

    @LocalServerPort
    int port;

    private String email;

    @BeforeEach
    void setUp() {
        // The per-IP login/registration counters are shared by every test, since they all
        // come from loopback, and would otherwise throttle later tests in the run.
        redis.keys("login:*").forEach(redis::delete);
        redis.keys("register:*").forEach(redis::delete);
        email = "creator-" + UUID.randomUUID() + "@example.com";
    }

    // ---------------------------------------------------------------- 401 vs 403

    @Test
    void anonymousCallerGets401NotRedirectedOrForbidden() {
        assertThat(get("/api/v1/notifications", new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/v1/videos", new HttpHeaders()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /**
     * Prometheus has no session. It gets one route and one credential; the rest of the actuator
     * stays closed to it, and the token buys nothing anywhere else.
     */
    @Test
    void scrapeTokenOpensOnlyThePrometheusEndpoint() {
        HttpHeaders token = new HttpHeaders();
        token.setBearerAuth(SCRAPE_TOKEN);
        HttpHeaders wrong = new HttpHeaders();
        wrong.setBearerAuth(SCRAPE_TOKEN + "x");

        assertThat(get("/actuator/prometheus", new HttpHeaders()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/actuator/prometheus", wrong).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        ResponseEntity<String> scraped = get("/actuator/prometheus", token);
        assertThat(scraped.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(scraped.getBody()).contains("jvm_memory_used_bytes");

        // Not a general credential: other actuator routes and the API still refuse it.
        assertThat(get("/actuator/metrics", token).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/actuator/health", token).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/v1/notifications", token).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/internal/anything", token).getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }

    // ------------------------------------------------------- absolute session lifetime

    /**
     * Renewing extends the idle window, never the session: after 30 days (12 hours for an admin) from
     * the login the token is refused whatever else about it is valid, and the 401 says why.
     */
    @Test
    void aSessionPastItsAbsoluteLifetimeIsRefusedWithAnExplanation() {
        String pastLimit = tokenFor(Set.of("USER"), java.time.Duration.ofDays(31));
        String withinLimit = tokenFor(Set.of("USER"), java.time.Duration.ofDays(29));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(pastLimit);
        ResponseEntity<String> refused = get("/api/v1/auth/me", headers);

        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refused.getBody()).contains("SESSION_LIFETIME_EXCEEDED");
        assertThat(getStatus("/api/v1/auth/me", withinLimit)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anExpiredSessionCannotBeRenewedBackToLife() {
        String pastLimit = tokenFor(Set.of("USER"), java.time.Duration.ofDays(31));

        assertThat(postStatus("/api/v1/auth/refresh", pastLimit, null)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void anAdminSessionHasTheShorterLimit() {
        String thirteenHours = tokenFor(Set.of("USER", "ADMIN"), java.time.Duration.ofHours(13));
        String elevenHours = tokenFor(Set.of("USER", "ADMIN"), java.time.Duration.ofHours(11));
        String ordinaryUserThirteenHours = tokenFor(Set.of("USER"), java.time.Duration.ofHours(13));

        assertThat(getStatus("/api/v1/auth/me", thirteenHours)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(getStatus("/api/v1/auth/me", elevenHours)).isEqualTo(HttpStatus.OK);
        assertThat(getStatus("/api/v1/auth/me", ordinaryUserThirteenHours)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void renewingKeepsTheOriginalSignInTime() {
        String token = tokenFor(Set.of("USER"), java.time.Duration.ofDays(10));
        java.time.Instant before = jwtService.parse(token).authTime();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);

        ResponseEntity<Map> renewed = rest.exchange(
                url("/api/v1/auth/refresh"), HttpMethod.POST, new HttpEntity<>(headers), Map.class);

        assertThat(renewed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jwtService.parse((String) renewed.getBody().get("token")).authTime()).isEqualTo(before);
    }

    /** Realtime is an opt-in experiment: with the flag off the route does not exist, so clients poll. */
    @Test
    void theRealtimeStreamDoesNotExistUnlessEnabled() {
        String token = registerAndLogin();

        assertThat(getStatus("/api/v1/events/stream", token)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/api/v1/events/stream", new HttpHeaders()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /**
     * The anonymous read tier: public content is readable without a session, so a
     * shared link, a search result and a creator page all resolve for a stranger.
     * The feed used to answer 401 here, which is what made every one of those
     * terminate at a signup wall.
     */
    @Test
    void publicContentIsReadableWithoutASession() {
        HttpHeaders none = new HttpHeaders();

        assertThat(get("/api/v1/feed", none).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/v1/search?q=anything", none).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /**
     * The other half of that decision, and the one worth guarding: reading is
     * open, participating is not. Each of these is a write, and each must still
     * refuse a caller with no session.
     */
    @Test
    void writesStillRequireASessionWhenReadsDoNot() {
        HttpHeaders none = new HttpHeaders();
        String videoId = UUID.randomUUID().toString();
        String creatorId = UUID.randomUUID().toString();

        assertThat(postStatusAnonymous("/api/v1/videos/" + videoId + "/likes")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postStatusAnonymous("/api/v1/videos/" + videoId + "/comments"))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postStatusAnonymous("/api/v1/videos/" + videoId + "/views")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postStatusAnonymous("/api/v1/creators/" + creatorId + "/follow"))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postStatusAnonymous("/api/v1/reports/" + videoId)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postStatusAnonymous("/api/v1/uploads")).isEqualTo(HttpStatus.UNAUTHORIZED);

        // And the caller's own things stay private.
        assertThat(get("/api/v1/auth/me", none).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/v1/favorites/collections", none).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /**
     * A media asset is never readable on the strength of the path alone. Opening
     * /media/** in the security config moved the whole decision to the gateway,
     * which still requires a valid playback cookie — so a request without one is
     * refused exactly as before.
     */
    @Test
    void mediaStillRefusesARequestWithNoPlaybackCookie() {
        assertThat(get("/media/videos/" + UUID.randomUUID() + "/1/master.m3u8", new HttpHeaders())
                        .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /** A POST with no credentials at all, for asserting that writes stay closed. */
    private HttpStatus postStatusAnonymous(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return (HttpStatus) rest.exchange(
                        url(path), HttpMethod.POST, new HttpEntity<>(Map.of(), headers), String.class)
                .getStatusCode();
    }

    /**
     * The distinction the admin client branches on: 401 means "not signed in",
     * 403 means "signed in, but not an admin". Reporting the second as 500 would
     * still refuse the request, which is why this went unnoticed.
     */
    @Test
    void authenticatedNonAdminGets403OnEveryAdminEndpoint() {
        String token = tokenFor(Set.of("USER"));
        String videoId = UUID.randomUUID().toString();

        assertThat(getStatus("/internal/v1/videos/pending", token)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(getStatus("/internal/v1/appeals/pending", token)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postStatus("/internal/v1/videos/" + videoId + "/approve", token, null))
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postStatus("/internal/v1/videos/" + videoId + "/quarantine", token, Map.of("reason", "x")))
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postStatus("/internal/v1/videos/" + videoId + "/remove", token, Map.of("reason", "x")))
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postStatus("/internal/v1/videos/" + videoId + "/reprocess", token, null))
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postStatus("/internal/v1/videos/" + videoId + "/moderator-playback-session", token, null))
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postStatus("/internal/v1/accounts/" + videoId + "/suspend", token, Map.of("reason", "x")))
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(getStatus("/internal/v1/comments/" + videoId, token)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postStatus("/internal/v1/comments/" + videoId + "/remove", token, Map.of("reason", "x")))
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void adminReachesAdminEndpoints() {
        String token = tokenFor(Set.of("USER", "ADMIN"));
        // Not 403: the role check passes. The queue is simply empty.
        assertThat(getStatus("/internal/v1/videos/pending", token)).isEqualTo(HttpStatus.OK);
    }

    // ------------------------------------------------------------ MODERATOR versus ADMIN

    /** Role check passed: whatever the route answers (200, 400, 404), it did not refuse the caller. */
    private void assertReaches(HttpStatus status, String what) {
        assertThat(status).as(what).isNotIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }

    private void assertRefused(HttpStatus status, String what) {
        assertThat(status).as(what).isEqualTo(HttpStatus.FORBIDDEN);
    }

    /** Ids no row exists for: the role check is what is under test, and it runs before any lookup. */
    private static final String SOME_ID = "00000000-0000-0000-0000-000000000001";

    @Test
    void aModeratorWorksTheReviewAndReportQueues() {
        String token = tokenFor(Set.of("USER", "MODERATOR"));

        assertThat(getStatus("/internal/v1/videos/pending", token)).isEqualTo(HttpStatus.OK);
        assertThat(getStatus("/internal/v1/reports/open", token)).isEqualTo(HttpStatus.OK);
        assertReaches(getStatus("/internal/v1/videos/" + SOME_ID, token), "video lookup");
        assertReaches(postStatus("/internal/v1/videos/" + SOME_ID + "/approve", token, null), "approve");
        assertReaches(
                postStatus("/internal/v1/videos/" + SOME_ID + "/reject", token, Map.of("policyCategory", "SPAM", "reason", "x")),
                "reject");
        assertReaches(postStatus("/internal/v1/videos/" + SOME_ID + "/moderator-playback-session", token, null), "preview");
        assertReaches(
                postStatus("/internal/v1/reports/" + SOME_ID + "/resolve", token, Map.of("resolution", "DISMISSED")),
                "resolve report");
        // A reported comment: read it, take it down. No row exists, so both get as far as "not found".
        assertThat(getStatus("/internal/v1/comments/" + SOME_ID, token)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(postStatus("/internal/v1/comments/" + SOME_ID + "/remove", token, Map.of("reason", "x")))
                .isEqualTo(HttpStatus.NOT_FOUND);
        // The hold a report may call for. Lifting it, and removing the video, stay with admins (next test).
        assertReaches(postStatus("/internal/v1/videos/" + SOME_ID + "/quarantine", token, Map.of("reason", "x")), "quarantine");
    }

    /**
     * What a moderator must not do: decide an appeal against a moderator, lift a hold or delete a video,
     * act on an account, or read the audit trail and the operational endpoints.
     */
    @Test
    void aModeratorIsRefusedEveryAdminOnlyRoute() {
        String token = tokenFor(Set.of("USER", "MODERATOR"));
        Map<String, String> reason = Map.of("reason", "x");

        assertRefused(getStatus("/internal/v1/appeals/pending", token), "list appeals");
        assertRefused(postStatus("/internal/v1/appeals/" + SOME_ID + "/approve", token, reason), "approve appeal");
        assertRefused(postStatus("/internal/v1/appeals/" + SOME_ID + "/deny", token, reason), "deny appeal");
        assertRefused(postStatus("/internal/v1/videos/" + SOME_ID + "/restore", token, null), "restore");
        assertRefused(postStatus("/internal/v1/videos/" + SOME_ID + "/remove", token, reason), "remove");
        assertRefused(postStatus("/internal/v1/videos/" + SOME_ID + "/reprocess", token, null), "reprocess");
        assertRefused(getStatus("/internal/v1/accounts", token), "list accounts");
        assertRefused(postStatus("/internal/v1/accounts/" + SOME_ID + "/suspend", token, reason), "suspend account");
        assertRefused(postStatus("/internal/v1/accounts/" + SOME_ID + "/reinstate", token, reason), "reinstate account");
        assertRefused(getStatus("/internal/v1/audit", token), "audit");
        assertRefused(getStatus("/internal/v1/audit/by-actor", token), "audit by actor");
        assertRefused(getStatus("/actuator/metrics", token), "actuator");
    }

    /** A route nobody has listed for moderators is closed to them, so adding one is private by default. */
    @Test
    void aRouteUnderInternalThatWasNeverListedForModeratorsIsClosedToThem() {
        String token = tokenFor(Set.of("USER", "MODERATOR"));

        assertRefused(getStatus("/internal/v1/not-a-route-yet", token), "unlisted GET");
        assertRefused(postStatus("/internal/v1/videos/" + SOME_ID + "/some-new-action", token, null), "unlisted POST");
    }

    /** The reason is what the creator is shown, and the version is what keeps a decision to what was read. */
    @Test
    void anAppealDecisionWithoutAReasonOrTheVersionItWasMadeOnIsRejected() {
        String token = tokenFor(Set.of("USER", "ADMIN"));

        for (String verb : List.of("approve", "deny")) {
            String path = "/internal/v1/appeals/" + SOME_ID + "/" + verb;
            assertThat(postStatus(path, token, null)).as(verb + " without a body").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(postStatus(path, token, Map.of("expectedVersion", 0)))
                    .as(verb + " without a reason")
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(postStatus(path, token, Map.of("reason", "  ", "expectedVersion", 0)))
                    .as(verb + " with a blank reason")
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(postStatus(path, token, Map.of("reason", "because")))
                    .as(verb + " without a version")
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(postStatus(path, token, Map.of("reason", "x".repeat(501), "expectedVersion", 0)))
                    .as(verb + " with a reason over the limit")
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    @Test
    void anAdminReachesTheModeratorRoutesAndTheAdminOnlyOnes() {
        String token = tokenFor(Set.of("USER", "ADMIN"));
        Map<String, String> reason = Map.of("reason", "x");

        assertThat(getStatus("/internal/v1/videos/pending", token)).isEqualTo(HttpStatus.OK);
        assertThat(getStatus("/internal/v1/reports/open", token)).isEqualTo(HttpStatus.OK);
        assertReaches(postStatus("/internal/v1/videos/" + SOME_ID + "/approve", token, null), "approve");
        assertReaches(postStatus("/internal/v1/videos/" + SOME_ID + "/moderator-playback-session", token, null), "preview");

        assertThat(getStatus("/internal/v1/appeals/pending", token)).isEqualTo(HttpStatus.OK);
        assertReaches(getStatus("/internal/v1/audit", token), "audit");
        assertReaches(postStatus("/internal/v1/videos/" + SOME_ID + "/quarantine", token, reason), "quarantine");
        assertReaches(postStatus("/internal/v1/accounts/" + SOME_ID + "/suspend", token, reason), "suspend account");
    }

    // ------------------------------------------------------------------- BOLA

    @Test
    void readingAnotherAccountIsRefused() {
        String mine = registerAndLogin();
        String someoneElse = UUID.randomUUID().toString();

        assertThat(getStatus("/api/v1/accounts/" + someoneElse, mine)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    /**
     * A non-owner gets "not found" rather than "forbidden", so the API does not
     * confirm that a video id exists to someone not entitled to know.
     */
    @Test
    void previewSessionForSomeoneElsesVideoDoesNotConfirmItExists() {
        String token = registerAndLogin();
        assertThat(postStatus(
                        "/api/v1/videos/" + UUID.randomUUID() + "/preview-playback-session", token, null))
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void uploadSessionOfAnotherAccountIsNotReadable() {
        String token = registerAndLogin();
        assertThat(getStatus("/api/v1/uploads/" + UUID.randomUUID(), token)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // --------------------------------------------------------- token integrity

    @Test
    void aTokenSignedWithTheWrongKeyIs401() {
        // Same claims, different signature: only the signature makes this invalid.
        String forged = "eyJhbGciOiJIUzI1NiJ9."
                + "eyJzdWIiOiJhZG1pbiIsInJvbGVzIjpbIkFETUlOIl19."
                + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        assertThat(getStatus("/internal/v1/videos/pending", forged)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /**
     * Logout must end the session for the bearer token too, not just clear the
     * cookie — the same token is handed to the SPA in the login response and a
     * stateless token is otherwise good until it expires.
     */
    @Test
    void aTokenIsRejectedAfterLogout() {
        String token = registerAndLogin();
        assertThat(getStatus("/api/v1/auth/me", token)).isEqualTo(HttpStatus.OK);

        assertThat(postStatus("/api/v1/auth/logout", token, null)).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(getStatus("/api/v1/auth/me", token)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /**
     * Suspension has to take effect on the next request. Previously the token
     * stayed good for the rest of its TTL — up to 30 minutes of full API access
     * after an admin suspended the account.
     */
    @Test
    void aSuspendedAccountLosesApiAccessImmediately() {
        String token = registerAndLogin();
        String accountId = jwtService.parse(token).accountId();
        assertThat(getStatus("/api/v1/auth/me", token)).isEqualTo(HttpStatus.OK);

        String adminToken = tokenFor(Set.of("ADMIN"));
        assertThat(postStatus("/internal/v1/accounts/" + accountId + "/suspend", adminToken, Map.of("reason", "test")))
                .isEqualTo(HttpStatus.OK);

        assertThat(getStatus("/api/v1/auth/me", token)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // ------------------------------------------------------- 400, not 500

    @Test
    void aMalformedPathIdIs400() {
        String token = registerAndLogin();
        assertThat(getStatus("/api/v1/videos/not-a-uuid", token)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getStatus("/api/v1/creators/not-a-uuid", token)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getStatus("/api/v1/uploads/not-a-uuid", token)).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void malformedJsonIs400() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = rest.exchange(
                url("/api/v1/accounts"),
                HttpMethod.POST,
                new HttpEntity<>("{\"email\": ", headers),
                String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void anOutOfRangeQueryParameterIs400() {
        String token = tokenFor(Set.of("ADMIN"));
        // @Min(1) @Max(100) on the moderation queue's page size.
        assertThat(getStatus("/internal/v1/videos/pending?limit=100000", token)).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aBlankSearchQueryIs400() {
        String token = registerAndLogin();
        assertThat(getStatus("/api/v1/search?q=", token)).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aSearchQueryOver128CharactersIs400() {
        String token = registerAndLogin();

        assertThat(getStatus("/api/v1/search?q=" + "a".repeat(129), token)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getStatus("/api/v1/search?q=" + "a".repeat(128), token)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void aNegativeFeedPageIs400() {
        String token = registerAndLogin();
        assertThat(getStatus("/api/v1/feed?page=-1", token)).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void validationFailureNamesTheOffendingFields() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = rest.exchange(
                url("/api/v1/accounts"),
                HttpMethod.POST,
                new HttpEntity<>(Map.of("email", "not-an-email", "password", "short", "displayName", ""), headers),
                Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> errors = (Map<String, Object>) response.getBody().get("errors");
        assertThat(errors).containsKeys("email", "password");
    }

    // --------------------------------------------------- actuator exposure

    @Test
    void probesArePublicButTheDetailedHealthReportIsNot() {
        assertThat(get("/actuator/health/liveness", new HttpHeaders()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/actuator/health/readiness", new HttpHeaders()).getStatusCode())
                .isIn(HttpStatus.OK, HttpStatus.SERVICE_UNAVAILABLE);

        // The aggregate report names datasource URLs, broker addresses and disk
        // paths, so it is not public.
        assertThat(get("/actuator/health", new HttpHeaders()).getStatusCode())
                .isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
        assertThat(get("/actuator/prometheus", new HttpHeaders()).getStatusCode())
                .isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
        assertThat(get("/actuator/metrics", new HttpHeaders()).getStatusCode())
                .isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }

    @Test
    void anAuthenticatedNonAdminStillCannotReadPrometheus() {
        assertThat(getStatus("/actuator/prometheus", registerAndLogin())).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ------------------------------------------------------------- helpers

    /**
     * A token for a real account holding {@code roles} in the database. The filter takes
     * roles from the account, not from the token, so a token signed for an id with no row
     * (or whose claim disagrees with the row) is rejected by design.
     */
    private String tokenFor(Set<String> roles) {
        return tokenFor(roles, null);
    }

    /** As above, for a session that began {@code signedInAgo} ago (null: just now). */
    private String tokenFor(Set<String> roles, java.time.Duration signedInAgo) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<?, ?> created = rest.exchange(
                        url("/api/v1/accounts"),
                        HttpMethod.POST,
                        new HttpEntity<>(
                                Map.of(
                                        "email", "role-" + UUID.randomUUID() + "@example.com",
                                        "password", "correct-horse-battery",
                                        "displayName", "Role Holder"),
                                headers),
                        Map.class)
                .getBody();
        String accountId = (String) created.get("accountId");
        jdbc.update("UPDATE account.account SET roles = ? WHERE account_id = ?::uuid", String.join(",", roles), accountId);
        return signedInAgo == null
                ? jwtService.issue(accountId, roles).token()
                : jwtService.issue(accountId, roles, java.time.Instant.now().minus(signedInAgo)).token();
    }

    private String registerAndLogin() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        rest.exchange(
                url("/api/v1/accounts"),
                HttpMethod.POST,
                new HttpEntity<>(
                        Map.of("email", email, "password", "correct-horse-battery", "displayName", "Test Creator"),
                        headers),
                Map.class);
        ResponseEntity<Map> login = rest.exchange(
                url("/api/v1/auth/login"),
                HttpMethod.POST,
                new HttpEntity<>(Map.of("email", email, "password", "correct-horse-battery"), headers),
                Map.class);
        return (String) login.getBody().get("token");
    }

    private HttpStatus getStatus(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return (HttpStatus) get(path, headers).getStatusCode();
    }

    private HttpStatus postStatus(String path, String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return (HttpStatus) rest.exchange(
                        url(path), HttpMethod.POST, new HttpEntity<>(body, headers), String.class)
                .getStatusCode();
    }

    private ResponseEntity<String> get(String path, HttpHeaders headers) {
        return rest.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
