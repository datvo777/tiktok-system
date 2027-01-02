package com.shortvideo.social.api;

import java.time.Duration;

/**
 * Brings the maintained like and comment totals back in line with the source tables.
 *
 * <p>The totals are fed by events, which can be lost (an instance still on code that does not
 * emit them during a rolling deploy, a dead-lettered event) or, rarely, applied twice. This
 * recounts a page of videos from {@code social.video_like} and {@code social.comment} and
 * corrects any total that disagrees.
 *
 * <p>Covers videos that already have a stored total. A video whose every event was lost has no
 * row to find; the migration's backfill covers the videos that existed when the table did.
 */
public interface EngagementReconciler {

    /**
     * @param afterVideoId resume after this video id; null starts from the beginning
     * @param quietFor leave a total alone if an event touched it more recently than this, since
     *     one may still be in flight and a correction made now would count it twice
     */
    Sweep reconcile(String afterVideoId, int limit, Duration quietFor);

    /**
     * @param lastVideoId where the next call should resume; null once the sweep reached the end
     * @param checked how many videos were recounted
     * @param corrected how many stored totals were wrong
     */
    record Sweep(String lastVideoId, int checked, int corrected) {}

    /**
     * The same for each video's stored view total, recounted from {@code social.video_view}.
     *
     * <p>That total is bumped in the transaction that records a first view, so it is not in doubt
     * the way an event-fed total is, and there is no quiet period: a correction adds the
     * difference it measured and a view committing meanwhile adds one to the source and to the
     * total alike. What it repairs is a view recorded by code that did not bump the total.
     * Covers videos that already have a stored total.
     *
     * @param afterVideoId resume after this video id; null starts from the beginning
     */
    Sweep reconcileViews(String afterVideoId, int limit);

    /**
     * The same for the like and comment totals the counts endpoint shows, recounted from
     * {@code social.video_like} and {@code social.comment}. These are separate from the event-fed
     * totals {@link #reconcile} repairs: they are written in the transaction of the like or
     * comment, so like the view total they need no quiet period, and what they repair is a like or
     * comment written by code that did not move them. Covers videos that already have a stored
     * total.
     *
     * @param afterVideoId resume after this video id; null starts from the beginning
     */
    Sweep reconcileDisplayTotals(String afterVideoId, int limit);
}
