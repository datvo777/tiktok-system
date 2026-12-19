package com.shortvideo.app.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shortvideo.social.api.EngagementReconciler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class DisplayTotalReconciliationJobTest {

    private final EngagementReconciler reconciler = mock(EngagementReconciler.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final DisplayTotalReconciliationJob job = new DisplayTotalReconciliationJob(reconciler, meters, 500);

    @Test
    void resumesWhereTheLastPageEndedAndStartsOverAfterTheEnd() {
        when(reconciler.reconcileDisplayTotals(eq(null), anyInt()))
                .thenReturn(new EngagementReconciler.Sweep("v200", 200, 0));
        job.reconcile();

        when(reconciler.reconcileDisplayTotals(eq("v200"), anyInt()))
                .thenReturn(new EngagementReconciler.Sweep(null, 40, 3));
        job.reconcile();

        // The sweep reached the end, so the next run begins again from the top.
        job.reconcile();
        verify(reconciler, times(2)).reconcileDisplayTotals(eq(null), anyInt());
    }

    @Test
    void countsWhatItCheckedAndWhatItHadToCorrect() {
        when(reconciler.reconcileDisplayTotals(eq(null), anyInt()))
                .thenReturn(new EngagementReconciler.Sweep(null, 40, 3));

        job.reconcile();

        assertThat(meters.get("social.display_totals.checked").counter().count()).isEqualTo(40);
        assertThat(meters.get("social.display_totals.corrected").counter().count()).isEqualTo(3);
    }
}
