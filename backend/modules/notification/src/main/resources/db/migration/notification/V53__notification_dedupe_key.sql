-- A key that names what a notification is about, so the same cause cannot notify twice.
--
-- A like that is taken back and given again is a new like event each time, and each one used to
-- produce its own "X liked your video" row. The key for a like is the liker and the video, so
-- the creator hears about that person liking that video once. Null for every notification that
-- has no such identity (comments, follows, moderation); those are unchanged.
ALTER TABLE notification.notification ADD COLUMN dedupe_key VARCHAR(120);

-- Partial: the rows without a key do not take part, and cost nothing here.
CREATE UNIQUE INDEX notification_recipient_dedupe_uq
    ON notification.notification (recipient_account_id, dedupe_key)
    WHERE dedupe_key IS NOT NULL;
