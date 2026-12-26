ALTER TABLE client_tokens ADD COLUMN expires_at TIMESTAMPTZ;
UPDATE client_tokens SET expires_at = CURRENT_TIMESTAMP + INTERVAL '90 days';
ALTER TABLE client_tokens ALTER COLUMN expires_at SET NOT NULL;
