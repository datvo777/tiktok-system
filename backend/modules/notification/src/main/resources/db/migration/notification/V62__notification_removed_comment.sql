-- Remembers comments that have already been removed so a comment or reply event arriving late
-- (for example after an outbox retry let the delete overtake it, or after a DLT replay) does not
-- create a notification for a comment that no longer exists, or restore a withdrawn one.
CREATE TABLE notification.removed_comment (
    comment_id UUID PRIMARY KEY,
    removed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
