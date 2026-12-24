ALTER TABLE payments
    ADD COLUMN resolution_attempts BIGINT NOT NULL DEFAULT 0 CHECK (resolution_attempts >= 0);

UPDATE payments
SET next_check_at = CURRENT_TIMESTAMP
WHERE state = 'UNKNOWN' AND next_check_at IS NULL;

CREATE INDEX payments_due_for_resolution
    ON payments (next_check_at, id) WHERE state = 'UNKNOWN';
