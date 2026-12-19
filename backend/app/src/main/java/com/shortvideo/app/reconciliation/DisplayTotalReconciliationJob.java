package com.shortvideo.app.reconciliation;

import com.shortvideo.social.api.EngagementReconciler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps each video's stored like and comment totals, the ones the counts endpoint shows, honest by
 * recounting a page of videos from {@code social.video_like} and {@code social.comment} on every
 * run and adding the difference where they disagree. The source tables stay authoritative.
 *
 * <p>The totals move in the transaction of the like or comment, so a correction means one was
 * written by code that did not do that, such as an instance still on the old version during a
 * rolling deploy. It should be rare, and counts as a warning.
 *
 * <p>A page a run, so a full pass takes (videos / page size) x interval: a million videos at 500 every
 * five minutes is about three and a half days, and the resume point is in memory, so a restart starts
 * again from the top. That is acceptable for a safety net that should find nothing; raise the page
 * size (or lower {@code shortvideo.reconciliation.interval}) if the {@code social.display_totals.corrected}
 * counter shows it is finding things.
 *
 * <p>Separate from {@link EngagementReconciliationJob}, which repairs the event-fed totals the
 * feed ranks on, and from {@link ViewCountReconciliationJob}, which does the same for views.
 */
@Component
public class DisplayTotalReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(DisplayTotalReconciliationJob.class);
    private final EngagementReconciler reconciler;
    private final Counter corrected;
    private final Counter checked;
    private final int pageSize;

    /** Resume point, per instance, reset once a sweep reaches the end of the table. */
    private String cursor = null;

    public DisplayTotalReconciliationJob(
            EngagementReconciler reconciler,
            MeterRegistry meters,
            @Value("${shortvideo.reconciliation.display-totals.page-size:500}") int pageSize) {
        this.reconciler = reconciler;
        this.pageSize = pageSize;
        this.corrected = Counter.builder("social.display_totals.corrected").register(meters);
        this.checked = Counter.builder("social.display_totals.checked").register(meters);
    }

    @Scheduled(fixedDelayString = "${shortvideo.reconciliation.interval:5m}", initialDelayString = "150s")
    // One instance at a time, as for the other sweeps: the cursor is per instance.
    @SchedulerLock(name = "displayTotalReconciliation", lockAtMostFor = "PT10M", lockAtLeastFor = "PT1M")
    public void reconcile() {
        EngagementReconciler.Sweep sweep = reconciler.reconcileDisplayTotals(cursor, pageSize);
        cursor = sweep.lastVideoId();
        checked.increment(sweep.checked());
        if (sweep.corrected() > 0) {
            corrected.increment(sweep.corrected());
            log.warn(
                    "Corrected {} of {} video like and comment totals that had drifted from the source tables",
                    sweep.corrected(),
                    sweep.checked());
        }
    }
}
