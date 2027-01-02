-- A stored total of distinct viewers per video, so that showing a video's view count is a lookup
-- and not a count over every viewer it has had.
--
-- /counts is public and the client asks once per card shown. Counting social.video_view for it is
-- linear in the viewers: about 45 ms at a million viewers on PostgreSQL 17, and the full counts
-- query of a five-million-viewer video managed a few calls a second under concurrent load. Views
-- are the largest table by far, so they were the part that grew without bound.
--
-- Unlike the like and comment totals (V51), this one is not fed by events. A view is the
-- highest-volume write on the platform and deliberately emits no event, so one outbox row and one
-- Kafka message behind every play would swamp the relay. The total is bumped instead in the same
-- transaction as the first view by an account, which is also why it is exact and needs no
-- "trailing by a few seconds" allowance: the two commit or fail together.
--
-- The total is split into slots. One row per video would make every first view of a viral video
-- queue on the same row lock; a view picks a slot at random, so concurrent views mostly touch
-- different rows, and a read adds the few rows of one video together (at most 16, primary key).
-- A slot may go negative, because the reconciliation job corrects a drift by adding the
-- difference to one slot; only the sum means anything, and readers clamp it at zero.
--
-- The source table stays authoritative. A job recounts videos that have a total and adds the
-- difference, which also repairs whatever an instance still on the old code leaves behind during
-- a rolling deploy (it records views and does not bump the total).
CREATE TABLE social.video_view_count (
    video_id UUID NOT NULL,
    slot SMALLINT NOT NULL,
    view_count BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (video_id, slot)
);

-- Backfill from the source table, into slot 0. Views recorded after this runs bump the total
-- themselves. On a large production table this is one pass over social.video_view inside the
-- migration transaction; run it in a quiet period.
INSERT INTO social.video_view_count (video_id, slot, view_count)
SELECT video_id, 0, count(*) FROM social.video_view GROUP BY video_id;
