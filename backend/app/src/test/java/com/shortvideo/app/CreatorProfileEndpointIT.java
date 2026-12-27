package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.account.api.AccountState;
import com.shortvideo.account.domain.AccountService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@code GET /api/v1/creators/{id}} over HTTP against real PostgreSQL: non-active accounts
 * ({@code SUSPENDED}, {@code RESTRICTED}, {@code DELETED}) must answer identically to an unknown id
 * so the public profile route does not disclose moderation or account state.
 */
class CreatorProfileEndpointIT extends AbstractDatabaseIT {

    @Autowired TestRestTemplate rest;
    @Autowired AccountService accountService;
    @Autowired JdbcTemplate jdbc;

    @LocalServerPort int port;

    @Test
    void nonActiveAccountsAnswerIdenticallyToAnUnknownCreatorOverHttp() {
        String adminId = UUID.randomUUID().toString();
        String unknownId = UUID.randomUUID().toString();
        ResponseEntity<Map> unknown = rest.getForEntity(url("/api/v1/creators/" + unknownId), Map.class);

        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Map<String, Object> expectedBody = withoutInstance(unknown.getBody());

        for (AccountState state : List.of(AccountState.SUSPENDED, AccountState.RESTRICTED, AccountState.DELETED)) {
            String creatorId = activeAccount();
            assertThat(rest.getForEntity(url("/api/v1/creators/" + creatorId), Map.class).getStatusCode())
                    .as("before transition to %s", state)
                    .isEqualTo(HttpStatus.OK);

            accountService.changeState(creatorId, state, "test", adminId);

            ResponseEntity<Map> refused = rest.getForEntity(url("/api/v1/creators/" + creatorId), Map.class);
            assertThat(refused.getStatusCode()).as("state=%s", state).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(refused.getHeaders().getContentType())
                    .as("state=%s", state)
                    .isEqualTo(unknown.getHeaders().getContentType());
            assertThat(withoutInstance(refused.getBody()))
                    .as("state=%s", state)
                    .isEqualTo(expectedBody);
        }
    }

    @Test
    void profileCountsExcludeNonActivePeersAndRestoreOnReinstate() {
        String adminId = UUID.randomUUID().toString();
        String creator = activeAccount();
        String activePeer = activeAccount();
        String peer = activeAccount();

        followPair(activePeer, creator);
        followPair(peer, creator);
        followPair(creator, activePeer);
        followPair(creator, peer);

        assertProfileCounts(creator, 2, 2);

        for (AccountState state : List.of(AccountState.SUSPENDED, AccountState.RESTRICTED, AccountState.DELETED)) {
            accountService.changeState(peer, state, "test", adminId);
            assertProfileCounts(creator, 1, 1);

            accountService.changeState(peer, AccountState.ACTIVE, "test", adminId);
            assertProfileCounts(creator, 2, 2);
        }
    }

    private void assertProfileCounts(String creatorId, long expectedFollowers, long expectedFollowing) {
        ResponseEntity<Map> response = rest.getForEntity(url("/api/v1/creators/" + creatorId), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(number(response.getBody(), "followerCount")).isEqualTo(expectedFollowers);
        assertThat(number(response.getBody(), "followingCount")).isEqualTo(expectedFollowing);
    }

    private static Map<String, Object> withoutInstance(Map<?, ?> body) {
        assertThat(body).isNotNull();
        Map<String, Object> copy = new LinkedHashMap<>();
        body.forEach((key, value) -> {
            String name = String.valueOf(key);
            if (!"instance".equals(name)) {
                copy.put(name, value);
            }
        });
        return copy;
    }

    private static long number(Map<?, ?> body, String field) {
        return ((Number) body.get(field)).longValue();
    }

    private void followPair(String followerId, String followeeId) {
        jdbc.update(
                "INSERT INTO social.follow (follower_id, followee_id, created_at) VALUES (?::uuid, ?::uuid, now())",
                followerId,
                followeeId);
    }

    private String activeAccount() {
        UUID accountId = UUID.randomUUID();
        String suffix = accountId.toString().replace("-", "").substring(0, 12);
        String handle = "user_" + suffix;
        jdbc.update(
                """
                INSERT INTO account.account (
                    account_id, email, handle, handle_lower, password_hash, password_changed_at,
                    display_name, bio, state, roles, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'hash', now(), 'Alice', '', 'ACTIVE', 'USER', now(), now())
                """,
                accountId,
                suffix + "@example.com",
                handle,
                handle);
        return accountId.toString();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
