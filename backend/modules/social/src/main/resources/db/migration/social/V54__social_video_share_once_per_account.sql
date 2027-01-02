-- A share now counts once per account and video, so shareCount is how many accounts shared it.

-- Blocks inserts, not reads, so no duplicate can arrive between the delete and the constraint.
LOCK TABLE social.video_share IN EXCLUSIVE MODE;

-- Keeps each account's first share of a video.
DELETE FROM social.video_share later
USING social.video_share earlier
WHERE later.video_id = earlier.video_id
  AND later.account_id = earlier.account_id
  AND (later.created_at, later.share_id) > (earlier.created_at, earlier.share_id);

ALTER TABLE social.video_share
    ADD CONSTRAINT video_share_video_account_key UNIQUE (video_id, account_id);

-- The constraint's index leads with video_id, so it serves the count as well.
DROP INDEX social.video_share_video_idx;
