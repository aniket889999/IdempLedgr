-- Only this client may debit or read a customer account. Accounts without an
-- owner stay readable by the ledger but accept no payments.
ALTER TABLE accounts ADD COLUMN owner_client_id UUID;

CREATE TABLE settlement_uploads (
    id UUID PRIMARY KEY,
    uploaded_by TEXT NOT NULL CHECK (length(uploaded_by) > 0),
    file_sha256 BYTEA NOT NULL CHECK (octet_length(file_sha256) = 32),
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE settlement_lines ADD COLUMN upload_id UUID REFERENCES settlement_uploads (id);

-- A bank answer that the ledger could not apply. The reference may be unknown,
-- so it is not a foreign key. Recording a conflict never moves money.
CREATE TABLE settlement_conflicts (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bank_reference UUID NOT NULL,
    reason TEXT NOT NULL CHECK (reason IN (
        'FINAL_ANSWER_CONFLICT', 'STORED_LINE_CONFLICT', 'AMOUNT_MISMATCH', 'UNKNOWN_REFERENCE')),
    bank_answer TEXT NOT NULL CHECK (bank_answer IN ('CREDITED', 'DECLINED')),
    bank_amount_paise BIGINT CHECK (bank_amount_paise > 0),
    ledger_state TEXT,
    source TEXT NOT NULL CHECK (source IN ('SETTLEMENT_FILE', 'BANK_REPLY')),
    upload_id UUID REFERENCES settlement_uploads (id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE NULLS NOT DISTINCT (bank_reference, reason, bank_answer, bank_amount_paise, source)
);
