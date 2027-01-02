-- Serves the account-wide unread count query (WHERE recipient_account_id = ?
-- AND read = false AND retracted_at IS NULL) without scanning read or retracted
-- notification history.
CREATE INDEX notification_unread_idx
    ON notification.notification (recipient_account_id)
    WHERE read = false AND retracted_at IS NULL;
