package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.social.api.EngagementReconciler;
import com.shortvideo.social.domain.CommentView;
import com.shortvideo.social.domain.SocialService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The stored like and comment totals behind {@code /counts}, against real PostgreSQL: they move in
 * the transaction of the like or comment, so what is shown is exact straight after it with no wait
 * for an event, no concurrent change is lost, and the sweep repairs a total that has drifted from
 * the source tables, even while likes keep arriving.
 */
class LikeCommentCountIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // The limiters are per account and these tests use many; they are covered by their own tests.
        registry.add("shortvideo.social.write-rate-limit.enabled", () -> "false");
        registry.add("shortvideo.social.comment-rate-limit.enabled", () -> "false");
    }

    @Autowired SocialService social;
    @Autowired EngagementReconciler reconciler;
    @Autowired JdbcTemplate jdbc;

    @Test
    void aLikeShowsAtOnceAndAnUnlikeTakesItOff() {
        String video = eligibleVideo();
        String first = account();
        String second = account();

        social.like(video, first);
        social.like(video, second);
        assertThat(shownLikes(video)).isEqualTo(2);

        social.unlike(video, first);
        assertThat(shownLikes(video)).isEqualTo(1);

        // Neither a repeated like nor a repeated unlike moves it.
        social.like(video, second);
        social.unlike(video, first);
        assertThat(shownLikes(video)).isEqualTo(1);
        assertThat(storedLikes(video)).isEqualTo(1);
    }

    @Test
    void aVideoNobodyLikedOrCommentedOnShowsZero() {
        String video = eligibleVideo();

        assertThat(shownLikes(video)).isZero();
        assertThat(shownComments(video)).isZero();
    }

    @Test
    void commentsAndRepliesCountAndDeletingATopLevelCommentTakesItsRepliesWithIt() {
        String video = eligibleVideo();
        String author = account();
        CommentView first = social.comment(video, author, "first");
        social.reply(video, first.commentId(), account(), "reply one");
        social.reply(video, first.commentId(), account(), "reply two");
        social.comment(video, account(), "second");
        assertThat(shownComments(video)).isEqualTo(4);

        social.deleteComment(video, first.commentId(), author);
        assertThat(shownComments(video)).isEqualTo(1);

        // Deleting it again, or deleting what is already hidden, takes nothing more off.
        social.deleteComment(video, first.commentId(), author);
        assertThat(shownComments(video)).isEqualTo(1);
        assertThat(storedComments(video)).isEqualTo(1);
    }

    @Test
    void likesAndCommentsAreKeptApart() {
        String video = eligibleVideo();

        social.like(video, account());
        social.comment(video, account(), "hello");
        social.comment(video, account(), "again");

        assertThat(shownLikes(video)).isEqualTo(1);
        assertThat(shownComments(video)).isEqualTo(2);
    }

    @Test
    void concurrentLikesFromDifferentAccountsAreAllCounted() throws Exception {
        String video = eligibleVideo();
        int likers = 64;

        runConcurrently(likers, i -> social.like(video, UUID.randomUUID().toString()));

        assertThat(shownLikes(video)).isEqualTo(likers);
        assertThat(storedLikes(video)).isEqualTo(likers);
        assertThat(sourceLikes(video)).isEqualTo(likers);
    }

    @Test
    void concurrentLikesAndUnlikesByOneAccountEndWhereTheRowsDo() throws Exception {
        String video = eligibleVideo();
        String account = account();

        runConcurrently(32, i -> {
            if (i % 2 == 0) {
                social.like(video, account);
            } else {
                social.unlike(video, account);
            }
        });

        // Whichever order they ran in, the total says what the table says.
        assertThat(storedLikes(video)).isEqualTo(sourceLikes(video));
        assertThat(shownLikes(video)).isEqualTo(sourceLikes(video));
    }

    @Test
    void theSweepRepairsATotalThatIsTooLowOrTooHighOrSpreadOverSlots() {
        String tooLow = eligibleVideo();
        String tooHigh = eligibleVideo();
        String spread = eligibleVideo();
        String correct = eligibleVideo();
        for (String video : List.of(tooLow, tooHigh, spread, correct)) {
            for (int i = 0; i < 5; i++) {
                social.like(video, account());
            }
            social.comment(video, account(), "hello");
            social.comment(video, account(), "there");
        }
        jdbc.update("DELETE FROM social.video_engagement_slot WHERE video_id = ?::uuid", tooLow);
        jdbc.update("INSERT INTO social.video_engagement_slot VALUES (?::uuid, 0, 2, 2)", tooLow);
        jdbc.update("DELETE FROM social.video_engagement_slot WHERE video_id = ?::uuid", tooHigh);
        jdbc.update("INSERT INTO social.video_engagement_slot VALUES (?::uuid, 0, 9, 7)", tooHigh);
        // As a busy video's total is: spread over slots, one of them below zero.
        jdbc.update("DELETE FROM social.video_engagement_slot WHERE video_id = ?::uuid", spread);
        jdbc.update(
                "INSERT INTO social.video_engagement_slot VALUES (?::uuid, 3, 8, 0), (?::uuid, 9, -3, 1)",
                spread,
                spread);
        // The sweep leaves a right total alone: nothing is written for it.
        jdbc.update("DELETE FROM social.video_engagement_slot WHERE video_id = ?::uuid", correct);
        jdbc.update("INSERT INTO social.video_engagement_slot VALUES (?::uuid, 5, 5, 2)", correct);

        EngagementReconciler.Sweep sweep = reconciler.reconcileDisplayTotals(null, 100_000);

        assertThat(sweep.corrected()).isGreaterThanOrEqualTo(3);
        for (String video : List.of(tooLow, tooHigh, spread, correct)) {
            assertThat(storedLikes(video)).isEqualTo(5);
            assertThat(storedComments(video)).isEqualTo(2);
        }
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM social.video_engagement_slot WHERE video_id = ?::uuid AND slot = 0",
                        Integer.class,
                        correct))
                .isZero();
    }

    /**
     * During a rolling deploy an instance on the old code writes a like and touches no slot row, so
     * a video whose first likes all came from it has none. It did emit the event that creates the
     * feed's {@code video_engagement} row, which is how the sweep finds it.
     */
    @Test
    void theSweepReachesAVideoWhoseOnlyLikesCameFromAnInstanceThatWroteNoSlotRow() {
        String video = eligibleVideo();
        for (int i = 0; i < 3; i++) {
            jdbc.update(
                    "INSERT INTO social.video_like (video_id, account_id, created_at) VALUES (?::uuid, ?::uuid, now())",
                    video,
                    account());
        }
        jdbc.update("INSERT INTO social.video_engagement (video_id, like_count, comment_count) VALUES (?::uuid, 3, 0)", video);
        assertThat(shownLikes(video)).isZero();

        reconciler.reconcileDisplayTotals(null, 100_000);

        assertThat(shownLikes(video)).isEqualTo(3);
    }

    @Test
    void aTotalBelowZeroIsShownAsZero() {
        String video = eligibleVideo();
        jdbc.update("INSERT INTO social.video_engagement_slot VALUES (?::uuid, 0, -4, -2)", video);

        assertThat(shownLikes(video)).isZero();
        assertThat(shownComments(video)).isZero();
    }

    /** A viral comment has thousands of replies; a page of comments must not count them all. */
    @Test
    void theReplyCountStopsAtTheCap() {
        String video = eligibleVideo();
        CommentView top = social.comment(video, account(), "question");
        jdbc.update(
                "INSERT INTO social.comment (comment_id, video_id, account_id, body, created_at, parent_comment_id)"
                        + " SELECT gen_random_uuid(), ?::uuid, gen_random_uuid(), 'r', now(), ?::uuid"
                        + " FROM generate_series(1, 150)",
                video,
                top.commentId());

        assertThat(social.listComments(video, null, 0).items())
                .extracting(CommentView::replyCount)
                .containsExactly(100L);
    }

    @Test
    void aSweepRunningWhileLikesAndCommentsChangeNeitherLosesNorInventsOne() throws Exception {
        String video = eligibleVideo();
        social.like(video, account());
        // Give the sweep something to correct every time round.
        jdbc.update(
                "UPDATE social.video_engagement_slot SET like_count = like_count + 100, comment_count = comment_count + 50"
                        + " WHERE video_id = ?::uuid",
                video);

        AtomicBoolean writing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            Future<?> sweeper = pool.submit(() -> {
                while (writing.get()) {
                    reconciler.reconcileDisplayTotals(null, 100_000);
                }
            });
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                writers.add(pool.submit(() -> {
                    for (int i = 0; i < 50; i++) {
                        String liker = UUID.randomUUID().toString();
                        social.like(video, liker);
                        social.comment(video, liker, "c" + i);
                        if (i % 3 == 0) {
                            social.unlike(video, liker);
                        }
                    }
                }));
            }
            for (Future<?> writer : writers) {
                writer.get();
            }
            writing.set(false);
            sweeper.get();
        } finally {
            pool.shutdownNow();
        }
        reconciler.reconcileDisplayTotals(null, 100_000);

        assertThat(storedLikes(video)).isEqualTo(sourceLikes(video));
        assertThat(storedComments(video)).isEqualTo(sourceComments(video));
        assertThat(sourceComments(video)).isEqualTo(200);
    }

    private interface Task {
        void run(int index) throws Exception;
    }

    private void runConcurrently(int callers, Task task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                int index = i;
                results.add(pool.submit(() -> {
                    start.await();
                    task.run(index);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                result.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static String account() {
        return UUID.randomUUID().toString();
    }

    private long shownLikes(String video) {
        return social.videoCounts(video, null).counts().likeCount();
    }

    private long shownComments(String video) {
        return social.videoCounts(video, null).counts().commentCount();
    }

    private long storedLikes(String video) {
        return jdbc.queryForObject(
                "SELECT COALESCE(sum(like_count), 0) FROM social.video_engagement_slot WHERE video_id = ?::uuid",
                Long.class,
                video);
    }

    private long storedComments(String video) {
        return jdbc.queryForObject(
                "SELECT COALESCE(sum(comment_count), 0) FROM social.video_engagement_slot WHERE video_id = ?::uuid",
                Long.class,
                video);
    }

    private long sourceLikes(String video) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM social.video_like WHERE video_id = ?::uuid", Long.class, video);
    }

    private long sourceComments(String video) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM social.comment WHERE video_id = ?::uuid AND deleted_at IS NULL",
                Long.class,
                video);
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
