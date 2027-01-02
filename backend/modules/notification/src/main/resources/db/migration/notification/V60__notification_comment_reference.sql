-- Which comments a notification is about, so that it can open on one of them, and be withdrawn when
-- the last of them is removed.
--
-- One notification can stand for several comments: a burst by one person folds into one row. They
-- are all recorded in notification_comment, and notification.related_comment_id is the one it opens
-- on. parent_comment_id is set for a reply: removing a top-level comment takes its replies with it,
-- and announces only the one id.
--
-- A withdrawn notification is hidden, not deleted. Its row keeps the dedupe key, so posting,
-- removing and posting again inside the hour cannot notify each time; a later comment under the
-- same key brings the row back, pointing at that comment.
ALTER TABLE notification.notification
    ADD COLUMN related_comment_id UUID,
    ADD COLUMN retracted_at TIMESTAMPTZ;

CREATE TABLE notification.notification_comment (
    notification_id UUID NOT NULL
        REFERENCES notification.notification (notification_id) ON DELETE CASCADE,
    comment_id UUID NOT NULL,
    parent_comment_id UUID,
    added_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (notification_id, comment_id)
);

CREATE INDEX notification_comment_comment_idx
    ON notification.notification_comment (comment_id);
CREATE INDEX notification_comment_parent_idx
    ON notification.notification_comment (parent_comment_id)
    WHERE parent_comment_id IS NOT NULL;
