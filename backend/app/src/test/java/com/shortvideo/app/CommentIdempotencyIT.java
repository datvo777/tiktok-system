package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.social.domain.CommentView;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.social.domain.SocialService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A retried comment or reply, against real PostgreSQL: the second request with the same
 * Idempotency-Key returns the first comment and adds nothing — no second row, no second count, no
 * second event. The partial unique index and the {@code ON CONFLICT} that targets it are what is
 * being exercised, which a mocked repository cannot.
 */
class CommentIdempotencyIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortvideo.social.write-rate-limit.enabled", () -> "false");
        registry.add("shortvideo.social.comment-rate-limit.enabled", () -> "false");
    }

    @Autowired SocialService social;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;

    @Test
    void aRetryWithTheSameKeyReturnsTheFirstCommentAndAddsNothing() {
        String video = eligibleVideo();
        String author = account();

        double replaysBefore = meters.counter("social.comment.replayed", "kind", "comment").count();

        CommentView first = social.comment(video, author, "hello", "key-1");
        CommentView retry = social.comment(video, author, "hello", "key-1");

        assertThat(retry.commentId()).isEqualTo(first.commentId());
        assertThat(rows(video)).isEqualTo(1);
        assertThat(events(EventTypes.SOCIAL_VIDEO_COMMENTED, video)).isEqualTo(1);
        assertThat(meters.counter("social.comment.replayed", "kind", "comment").count() - replaysBefore)
                .isEqualTo(1);
    }

    @Test
    void theSameKeyFromAnotherAccountIsItsOwnComment() {
        String video = eligibleVideo();

        CommentView a = social.comment(video, account(), "hello", "shared-key");
        CommentView b = social.comment(video, account(), "hello", "shared-key");

        assertThat(b.commentId()).isNotEqualTo(a.commentId());
        assertThat(rows(video)).isEqualTo(2);
    }

    @Test
    void commentsWithoutAKeyAreNeverTreatedAsRetries() {
        String video = eligibleVideo();
        String author = account();

        social.comment(video, author, "same", null);
        social.comment(video, author, "same", null);

        assertThat(rows(video)).isEqualTo(2);
    }

    @Test
    void aKeyReusedForDifferentContentIsRefused() {
        String video = eligibleVideo();
        String author = account();
        social.comment(video, author, "first", "key-1");

        assertThatThrownBy(() -> social.comment(video, author, "second", "key-1"))
                .isInstanceOf(SocialExceptions.IdempotencyKeyConflict.class);
        assertThat(rows(video)).isEqualTo(1);
    }

    @Test
    void aKeyWhoseCommentWasDeletedIsRefusedRatherThanReturningAHiddenComment() {
        String video = eligibleVideo();
        String author = account();
        CommentView first = social.comment(video, author, "first", "key-1");
        social.deleteComment(video, first.commentId(), author);

        assertThatThrownBy(() -> social.comment(video, author, "first", "key-1"))
                .isInstanceOf(SocialExceptions.IdempotencyKeyConflict.class);
    }

    @Test
    void aReplyRetryReturnsTheFirstReply() {
        String video = eligibleVideo();
        CommentView parent = social.comment(video, account(), "question");
        String replier = account();

        CommentView first = social.reply(video, parent.commentId(), replier, "answer", "key-r");
        CommentView retry = social.reply(video, parent.commentId(), replier, "answer", "key-r");

        assertThat(retry.commentId()).isEqualTo(first.commentId());
        assertThat(rows(video)).isEqualTo(2);
    }

    private int rows(String video) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM social.comment WHERE video_id = ?::uuid", Integer.class, video);
    }

    private int events(String type, String video) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM platform.outbox_event WHERE event_type = ? AND payload::text LIKE ?",
                Integer.class,
                type,
                "%" + video + "%");
    }

    private static String account() {
        return UUID.randomUUID().toString();
    }

    /** A video the eligibility projection says is servable, created by someone else. */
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
}
