-- Separate monotonic version for asset lifecycle transitions (quarantine, restore,
-- retain-on-rejection, remove) so transcode retries/completions/watchdogs bumping
-- aggregate_version cannot break LIFECYCLE revocation clearing on restore.
ALTER TABLE video.video
    ADD COLUMN lifecycle_version BIGINT NOT NULL DEFAULT 0;

-- Preserve compatibility with existing quarantined rows whose platform.revocation
-- blocking_version was recorded from aggregate_version.
UPDATE video.video
SET lifecycle_version = aggregate_version;
