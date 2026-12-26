package com.shortvideo.app.reconciliation;

import com.shortvideo.social.api.EngagementReconciler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps each video's stored view total honest by recounting a page of videos from
 * {@code social.video_view} on every run and adding the difference where the two disagree. The
 * source table stays authoritative; the total only decides what the counts endpoint shows.
 *
 * <p>The total is bumped in the transaction that records a first view, so a correction means a view
 * was recorded by code that did not do that, such as an instance still on the old version during a
 * rolling deploy. It should be rare, and counts as a warning.
 *
 * <p>Separate from {@link EngagementReconciliationJob}: that one sweeps the like and comment totals,
 * which have a quiet period and their own table to page through.
 */
@Component
public class ViewCountReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ViewCountReconciliationJob.class);
    private static final int PAGE_SIZE = 200;

    private final EngagementReconciler reconciler;
    private final Counter corrected;
    private final Counter checked;

    /** Resume point, per instance, reset once a sweep reaches the end of the table. */
    private String cursor = null;

    public ViewCountReconciliationJob(EngagementReconciler reconciler, MeterRegistry meters) {
        this.reconciler = reconciler;
        this.corrected = Counter.builder("social.views.corrected").register(meters);
        this.checked = Counter.builder("social.views.checked").register(meters);
    }

    @Scheduled(fixedDelayString = "${shortvideo.reconciliation.interval:5m}", initialDelayString = "120s")
    // One instance at a time, as for the engagement sweep: the cursor is per instance.
    @SchedulerLock(name = "viewCountReconciliation", lockAtMostFor = "PT10M", lockAtLeastFor = "PT1M")
    public void reconcile() {
        EngagementReconciler.Sweep sweep = reconciler.reconcileViews(cursor, PAGE_SIZE);
        cursor = sweep.lastVideoId();
        checked.increment(sweep.checked());
        if (sweep.corrected() > 0) {
            corrected.increment(sweep.corrected());
            log.warn(
                    "Corrected {} of {} video view totals that had drifted from the source table",
                    sweep.corrected(),
                    sweep.checked());
        }
    }
}
