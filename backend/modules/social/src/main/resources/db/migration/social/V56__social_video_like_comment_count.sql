-- Stored like and comment totals per video for the counts endpoint, bumped in the same transaction
-- as the like or comment, so showing them is a lookup and not a count over every like and comment.
--
-- /counts is public and the client asks once per card shown. It counted social.video_like and
-- social.comment for it, which is linear in the engagement: about 43 ms to count 600,000 likes on
-- PostgreSQL 17 (see V51). V55 did the same for views; this finishes the job for the other two
-- totals the endpoint shows from the source tables.
--
-- This is not social.video_engagement (V51). That table is fed by events, trails a like by a few
-- seconds, and exists for the feed's ranking, which tolerates that. The counts endpoint is what a
-- person looks at right after pressing like, and the client refetches it then, so a total that
-- lags would take the number back down under their finger. Writing here in the transaction of the
-- like is what makes it exact, and the slots are what keep that from being a single hot row.
--
-- The total is split into slots, as in V55: a like picks a slot at random, so concurrent likes of
-- a viral video mostly touch different rows, and a read adds the few rows of one video together
-- (at most 16, primary key). Unlike views, likes and comments also go down, so a slot may be
-- negative; only the sum means anything, and readers clamp it at zero.
--
-- The source tables stay authoritative. A job recounts videos that have a row here and adds the
-- difference to one slot, which also repairs whatever an instance still on the old code leaves
-- behind during a rolling deploy (it writes likes and comments and does not touch these rows).
CREATE TABLE social.video_engagement_slot (
    video_id UUID NOT NULL,
    slot SMALLINT NOT NULL,
    like_count BIGINT NOT NULL DEFAULT 0,
    comment_count BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (video_id, slot)
);

-- Backfill from the source tables, into slot 0. Likes and comments written after this runs bump
-- the totals themselves. On a large production table this is one pass over social.video_like and
-- social.comment inside the migration transaction; run it in a quiet period.
INSERT INTO social.video_engagement_slot (video_id, slot, like_count, comment_count)
SELECT COALESCE(l.video_id, c.video_id), 0, COALESCE(l.n, 0), COALESCE(c.n, 0)
FROM (SELECT video_id, count(*) AS n FROM social.video_like GROUP BY video_id) l
FULL OUTER JOIN (
    SELECT video_id, count(*) AS n FROM social.comment WHERE deleted_at IS NULL GROUP BY video_id
) c ON c.video_id = l.video_id;
