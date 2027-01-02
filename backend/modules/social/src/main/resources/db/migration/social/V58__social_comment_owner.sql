-- Marks a comment written by the owner of the video it sits on.
--
-- Such a comment is shown and counted like any other, but it is not ranked on: comments weigh
-- twice a like and, unlike a like, can be repeated, so a creator could lift their own video by
-- talking to themselves. Recorded on the row because the totals the feed ranks on are recounted
-- from this table, and the recount has to leave the same comments out as the live deltas did.
--
-- Rows that already exist stay false: they are in the ranking totals today, and this module has
-- no record of who owned their video.
ALTER TABLE social.comment ADD COLUMN by_video_owner BOOLEAN NOT NULL DEFAULT false;
