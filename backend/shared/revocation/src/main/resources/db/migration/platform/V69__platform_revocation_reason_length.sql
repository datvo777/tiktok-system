-- Align revocation reason length with platform.admin_action.reason (VARCHAR(500))
-- so quarantine/remove notes and moderation "POLICY: reason" strings do not fail with 500.
ALTER TABLE platform.revocation
    ALTER COLUMN reason TYPE VARCHAR(500);
