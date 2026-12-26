package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shortvideo.social.domain.CommentView;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.social.domain.SocialService;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A reply and the removal of its parent at the same moment, against real PostgreSQL. Whichever goes
 * first, no live reply may be left under a removed comment. That rests on the reply locking the
 * parent and on the removal updating the parent before its replies; each test holds one side open
 * until the other is seen waiting on it.
 */
class CommentDeleteRaceIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortvideo.social.write-rate-limit.enabled", () -> "false");
        registry.add("shortvideo.social.comment-rate-limit.enabled", () -> "false");
    }

    @Autowired SocialService social;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;

    private final ExecutorService other = Executors.newSingleThreadExecutor();

    @AfterEach
    void stop() {
        other.shutdownNow();
    }

    @Test
    void aRemovalWaitsForAReplyBeingWrittenAndTakesItWithIt() throws Exception {
        String video = eligibleVideo();
        String author = account();
        CommentView parent = social.comment(video, author, "question");

        Future<?> removal = transactions.execute(tx -> {
            social.reply(video, parent.commentId(), account(), "answer");
            Future<?> waiting = other.submit(() -> social.deleteComment(video, parent.commentId(), author));
            awaitSomeoneWaitingOnUs();
            return waiting;
        });
        removal.get(10, TimeUnit.SECONDS);

        assertThat(liveComments(video)).isZero();
    }

    @Test
    void aReplyWaitsForARemovalInProgressAndIsRefused() {
        String video = eligibleVideo();
        String author = account();
        CommentView parent = social.comment(video, author, "question");

        Future<CommentView> reply = transactions.execute(tx -> {
            social.deleteComment(video, parent.commentId(), author);
            Future<CommentView> waiting =
                    other.submit(() -> social.reply(video, parent.commentId(), account(), "answer"));
            awaitSomeoneWaitingOnUs();
            return waiting;
        });

        assertThatThrownBy(() -> reply.get(10, TimeUnit.SECONDS))
                .hasCauseInstanceOf(SocialExceptions.CommentNotFound.class);
        assertThat(liveComments(video)).isZero();
    }

    /**
     * Returns once another connection is blocked by this transaction. Read from pg_locks, which is
     * live; pg_stat_activity is frozen for the length of a transaction.
     */
    private void awaitSomeoneWaitingOnUs() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            int waiting = jdbc.queryForObject(
                    "SELECT count(*) FROM pg_locks WHERE NOT granted"
                            + " AND pg_backend_pid() = ANY (pg_blocking_pids(pid))",
                    Integer.class);
            if (waiting > 0) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("The other transaction never waited for this one");
    }

    private int liveComments(String video) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM social.comment WHERE video_id = ?::uuid AND deleted_at IS NULL",
                Integer.class,
                video);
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
