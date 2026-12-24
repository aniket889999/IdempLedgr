CREATE TABLE credit_results (
    bank_reference UUID PRIMARY KEY,
    recipient_reference TEXT NOT NULL,
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    outcome TEXT NOT NULL CHECK (outcome IN ('CREDITED', 'DECLINED')),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
