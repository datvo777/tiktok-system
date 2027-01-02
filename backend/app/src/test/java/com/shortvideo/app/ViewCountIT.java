package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.social.api.EngagementReconciler;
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
 * The stored view total behind {@code /counts}, against real PostgreSQL: it is bumped once per
 * account and video in the transaction that records the view, no concurrent view is lost, and the
 * reconciliation sweep repairs a total that has drifted from {@code social.video_view}, even while
 * views keep arriving.
 */
class ViewCountIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // The limiter is per account and these tests use many; it is covered by its own tests.
        registry.add("shortvideo.social.write-rate-limit.enabled", () -> "false");
    }

    @Autowired SocialService social;
    @Autowired EngagementReconciler reconciler;
    @Autowired JdbcTemplate jdbc;

    @Test
    void aViewCountsOncePerAccountHoweverOftenItIsWatched() {
        String video = eligibleVideo();
        String first = UUID.randomUUID().toString();

        social.recordView(video, first, 3_000, false);
        social.recordView(video, first, 3_000, true);
        social.recordView(video, first, 5_000, true);
        social.recordView(video, UUID.randomUUID().toString(), 3_000, false);

        assertThat(shownViews(video)).isEqualTo(2);
        assertThat(storedViews(video)).isEqualTo(2);
    }

    @Test
    void aVideoNobodyWatchedShowsZero() {
        assertThat(shownViews(eligibleVideo())).isZero();
    }

    @Test
    void concurrentViewsFromDifferentAccountsAreAllCounted() throws Exception {
        String video = eligibleVideo();
        int viewers = 64;

        runConcurrently(viewers, i -> social.recordView(video, UUID.randomUUID().toString(), 3_000, false));

        assertThat(shownViews(video)).isEqualTo(viewers);
        assertThat(storedViews(video)).isEqualTo(viewers);
        assertThat(sourceViews(video)).isEqualTo(viewers);
    }

    @Test
    void concurrentRewatchesByOneAccountCountOnce() throws Exception {
        String video = eligibleVideo();
        String viewer = UUID.randomUUID().toString();

        runConcurrently(16, i -> social.recordView(video, viewer, 3_000, false));

        assertThat(shownViews(video)).isEqualTo(1);
        assertThat(sourceViews(video)).isEqualTo(1);
    }

    @Test
    void theSweepRepairsATotalThatIsTooLowOrTooHighOrMissing() {
        String tooLow = eligibleVideo();
        String tooHigh = eligibleVideo();
        String missing = eligibleVideo();
        String correct = eligibleVideo();
        for (String video : List.of(tooLow, tooHigh, missing, correct)) {
            for (int i = 0; i < 5; i++) {
                social.recordView(video, UUID.randomUUID().toString(), 3_000, false);
            }
        }
        jdbc.update("UPDATE social.video_view_count SET view_count = 2 WHERE video_id = ?::uuid", tooLow);
        jdbc.update("UPDATE social.video_view_count SET view_count = 9 WHERE video_id = ?::uuid", tooHigh);
        // Spread over two slots, as a busy video's total is.
        jdbc.update("DELETE FROM social.video_view_count WHERE video_id = ?::uuid", correct);
        jdbc.update("INSERT INTO social.video_view_count VALUES (?::uuid, 3, 2), (?::uuid, 9, 3)", correct, correct);
        // A video whose every view was recorded by code that did not bump the total has no row to
        // find; the sweep only covers videos that have one.
        jdbc.update("DELETE FROM social.video_view_count WHERE video_id = ?::uuid", missing);

        EngagementReconciler.Sweep sweep = reconciler.reconcileViews(null, 100_000);

        assertThat(sweep.corrected()).isGreaterThanOrEqualTo(2);
        assertThat(storedViews(tooLow)).isEqualTo(5);
        assertThat(storedViews(tooHigh)).isEqualTo(5);
        assertThat(storedViews(correct)).isEqualTo(5);
        assertThat(storedViews(missing)).isZero();
    }

    @Test
    void aSweepRunningWhileViewsArriveNeitherLosesNorInventsOne() throws Exception {
        String video = eligibleVideo();
        social.recordView(video, UUID.randomUUID().toString(), 3_000, false);
        // Give the sweep something to correct every time round.
        jdbc.update("UPDATE social.video_view_count SET view_count = view_count + 100 WHERE video_id = ?::uuid", video);

        AtomicBoolean viewing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            Future<?> sweeper = pool.submit(() -> {
                while (viewing.get()) {
                    reconciler.reconcileViews(null, 100_000);
                }
            });
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                writers.add(pool.submit(() -> {
                    for (int i = 0; i < 100; i++) {
                        social.recordView(video, UUID.randomUUID().toString(), 3_000, false);
                    }
                }));
            }
            for (Future<?> writer : writers) {
                writer.get();
            }
            viewing.set(false);
            sweeper.get();
        } finally {
            pool.shutdownNow();
        }
        reconciler.reconcileViews(null, 100_000);

        assertThat(sourceViews(video)).isEqualTo(401);
        assertThat(storedViews(video)).isEqualTo(401);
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

    private long shownViews(String video) {
        return social.videoCounts(video, null).counts().viewCount();
    }

    private long storedViews(String video) {
        return jdbc.queryForObject(
                "SELECT COALESCE(sum(view_count), 0) FROM social.video_view_count WHERE video_id = ?::uuid",
                Long.class,
                video);
    }

    private long sourceViews(String video) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM social.video_view WHERE video_id = ?::uuid", Long.class, video);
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
