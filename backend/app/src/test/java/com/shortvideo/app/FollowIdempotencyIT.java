package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.social.domain.SocialService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Follow idempotency and self-follow rejection against real PostgreSQL: repeating a follow keeps
 * one row in {@code social.follow} and appends one {@code social.creator.followed} outbox event.
 */
class FollowIdempotencyIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortvideo.social.write-rate-limit.enabled", () -> "false");
    }

    @Autowired SocialService social;
    @Autowired JdbcTemplate jdbc;

    @Test
    void followingTheSameCreatorTwiceCreatesOneRowAndOneOutboxEvent() {
        String follower = activeAccount();
        String followee = activeAccount();

        social.follow(follower, followee);
        social.follow(follower, followee);

        assertThat(followRows(follower, followee)).isEqualTo(1);
        assertThat(followEvents(follower, followee)).isEqualTo(1);
    }

    @Test
    void selfFollowIsRejectedWithoutWritingARowOrEvent() {
        String account = activeAccount();

        assertThatThrownBy(() -> social.follow(account, account))
                .isInstanceOf(SocialExceptions.CannotFollowSelf.class);

        assertThat(followRows(account, account)).isZero();
        assertThat(followEvents(account, account)).isZero();
    }

    private int followRows(String follower, String followee) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM social.follow WHERE follower_id = ?::uuid AND followee_id = ?::uuid",
                Integer.class,
                follower,
                followee);
    }

    private int followEvents(String follower, String followee) {
        return jdbc.queryForObject(
                """
                SELECT count(*) FROM platform.outbox_event
                WHERE event_type = ?
                  AND payload->'payload'->>'followerId' = ?
                  AND payload->'payload'->>'followeeId' = ?
                """,
                Integer.class,
                EventTypes.SOCIAL_CREATOR_FOLLOWED,
                follower,
                followee);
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
}
