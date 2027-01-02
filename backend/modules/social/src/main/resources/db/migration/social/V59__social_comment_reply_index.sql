-- Every read of a thread (its reply page, its reply count, the cascade on delete) wants only the
-- live replies of one parent. Replaces the index from V19, which also carried the removed ones.
CREATE INDEX comment_parent_live_idx
    ON social.comment (parent_comment_id, created_at, comment_id)
    WHERE deleted_at IS NULL;
DROP INDEX social.comment_parent_idx;
