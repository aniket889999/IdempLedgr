-- A finished payment cannot change: its postings are append-only and unique, and
-- the state check rejects a state without its matching posting. Each one is
-- therefore verified once, and its totals move into audited_balances.
ALTER TABLE payments ADD COLUMN audited_at TIMESTAMPTZ;
ALTER TABLE payments ADD CONSTRAINT payments_audited_only_when_final
    CHECK (audited_at IS NULL OR state IN ('PAID', 'REFUNDED'));
CREATE INDEX payments_not_yet_audited ON payments (id) WHERE audited_at IS NULL;

CREATE TABLE audited_balances (
    account_id UUID PRIMARY KEY REFERENCES accounts (id),
    delta_paise NUMERIC NOT NULL
);

-- Only the SHA-256 of a client's random token is stored.
CREATE TABLE client_tokens (
    token_sha256 BYTEA PRIMARY KEY CHECK (octet_length(token_sha256) = 32),
    client_id UUID NOT NULL,
    issued_by TEXT NOT NULL CHECK (length(issued_by) > 0),
    issued_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX client_tokens_by_client ON client_tokens (client_id) WHERE revoked_at IS NULL;

-- A DECLINED line in a file is a request to refund. A second operator decides.
CREATE TABLE decline_approvals (
    bank_reference UUID PRIMARY KEY REFERENCES payments (id),
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    upload_id UUID NOT NULL REFERENCES settlement_uploads (id),
    requested_by TEXT NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    approved_by TEXT,
    approved_at TIMESTAMPTZ,
    CONSTRAINT decline_approval_is_complete CHECK ((approved_by IS NULL) = (approved_at IS NULL)),
    CONSTRAINT decline_needs_two_people CHECK (approved_by <> requested_by)
);

-- Closing a conflict records what a person decided. It never moves money.
CREATE TABLE conflict_resolutions (
    conflict_id BIGINT PRIMARY KEY REFERENCES settlement_conflicts (id),
    resolved_by TEXT NOT NULL,
    note TEXT NOT NULL CHECK (length(note) BETWEEN 1 AND 1000),
    resolved_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
