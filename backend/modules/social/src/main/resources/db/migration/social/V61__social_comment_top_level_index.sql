-- The first page of a video's comments is its newest top-level ones. Through
-- comment_video_live_idx the replies are read and thrown away on the way there, so a run of
-- replies to old comments costs one row each: 300,000 of them took the page from under 1 ms to
-- 17 ms. This index holds only the rows that page can return, in the order it returns them.
CREATE INDEX comment_video_top_live_idx
    ON social.comment (video_id, created_at, comment_id)
    WHERE parent_comment_id IS NULL AND deleted_at IS NULL;
