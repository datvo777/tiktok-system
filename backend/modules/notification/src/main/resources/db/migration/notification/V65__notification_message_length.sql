-- DecisionRequest allows up to 500 characters for an appeal denial reason, and
-- ModerationNotificationListener prefixes "Your appeal was denied: " (24 chars),
-- producing up to 524 characters. Widen to 600 so long denials do not overflow
-- the column and land in the DLT.
ALTER TABLE notification.notification
    ALTER COLUMN message TYPE VARCHAR(600);
