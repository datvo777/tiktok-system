-- Stores who caused a social notification, so names are resolved at read time (reflecting renames
-- and locked/deleted accounts) and so notifications can later be grouped ("A and 99 others").
-- Nullable for existing rows and non-actor system/moderation notifications.
ALTER TABLE notification.notification
    ADD COLUMN actor_id UUID;

-- Supports grouping queries per recipient, type, and target video.
CREATE INDEX notification_group_idx
    ON notification.notification (recipient_account_id, type, related_video_id, created_at DESC)
    WHERE actor_id IS NOT NULL AND retracted_at IS NULL;
