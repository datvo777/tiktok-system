-- Per-recipient opt-out preferences for social notification types. Missing rows mean enabled.
-- Moderation, appeal, publication, and processing outcomes remain always enabled.
CREATE TABLE notification.notification_preference (
    account_id UUID NOT NULL,
    notification_type VARCHAR(50) NOT NULL,
    muted BOOLEAN NOT NULL DEFAULT true,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, notification_type)
);
