CREATE TABLE accounts (
    id UUID PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('CUSTOMER', 'IN_TRANSIT', 'SETTLEMENT')),
    balance_paise BIGINT,
    CONSTRAINT accounts_balance_is_valid CHECK (
        (kind = 'CUSTOMER' AND balance_paise IS NOT NULL AND balance_paise >= 0)
        OR (kind IN ('IN_TRANSIT', 'SETTLEMENT') AND balance_paise IS NULL)
    )
);

CREATE UNIQUE INDEX accounts_one_of_each_system_kind
    ON accounts (kind) WHERE kind <> 'CUSTOMER';

INSERT INTO accounts (id, kind) VALUES
    ('00000000-0000-0000-0000-000000000001', 'IN_TRANSIT'),
    ('00000000-0000-0000-0000-000000000002', 'SETTLEMENT');

CREATE TABLE payments (
    id UUID PRIMARY KEY, -- Also the stable bank reference
    client_id UUID NOT NULL,
    idempotency_key TEXT NOT NULL CHECK (length(idempotency_key) > 0),
    request_hash BYTEA NOT NULL CHECK (octet_length(request_hash) = 32),
    sender_account_id UUID NOT NULL REFERENCES accounts (id),
    recipient_reference TEXT NOT NULL CHECK (length(recipient_reference) > 0),
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    state TEXT NOT NULL DEFAULT 'PENDING',
    final_bank_answer TEXT,
    deadline_at TIMESTAMPTZ NOT NULL,
    next_check_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (client_id, idempotency_key),
    CONSTRAINT payments_final_answer_matches_state CHECK (
        (state IN ('PENDING', 'UNKNOWN') AND final_bank_answer IS NULL)
        OR (state = 'PAID' AND final_bank_answer IS NOT DISTINCT FROM 'CREDITED')
        OR (state = 'REFUNDED' AND final_bank_answer IS NOT DISTINCT FROM 'DECLINED')
    )
);

CREATE TABLE ledger_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id UUID NOT NULL REFERENCES payments (id),
    posting_type TEXT NOT NULL CHECK (posting_type IN ('HOLD', 'SETTLE', 'REFUND')),
    account_id UUID NOT NULL REFERENCES accounts (id),
    delta_paise BIGINT NOT NULL CHECK (delta_paise <> 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (payment_id, posting_type, account_id)
);

-- Each final posting spends the same in-transit amount exactly once.
CREATE UNIQUE INDEX ledger_one_final_posting_per_payment
    ON ledger_entries (payment_id)
    WHERE posting_type IN ('SETTLE', 'REFUND') AND delta_paise < 0;

CREATE INDEX ledger_account_statement ON ledger_entries (account_id, id);

CREATE TABLE outbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id UUID NOT NULL UNIQUE REFERENCES payments (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    sent_at TIMESTAMPTZ
);

CREATE TABLE bank_replies (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bank_reference UUID NOT NULL,
    raw_reply TEXT NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE settlement_lines (
    bank_reference UUID PRIMARY KEY,
    final_answer TEXT NOT NULL CHECK (final_answer IN ('CREDITED', 'DECLINED')),
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE FUNCTION keep_payment_request_immutable() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF ROW(NEW.id, NEW.client_id, NEW.idempotency_key, NEW.request_hash,
           NEW.sender_account_id, NEW.recipient_reference, NEW.amount_paise)
       IS DISTINCT FROM
       ROW(OLD.id, OLD.client_id, OLD.idempotency_key, OLD.request_hash,
           OLD.sender_account_id, OLD.recipient_reference, OLD.amount_paise) THEN
        RAISE EXCEPTION 'The original payment request is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_request_is_immutable
    BEFORE UPDATE OF id, client_id, idempotency_key, request_hash,
                     sender_account_id, recipient_reference, amount_paise ON payments
    FOR EACH ROW EXECUTE FUNCTION keep_payment_request_immutable();

CREATE FUNCTION reject_ledger_rewrite() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Ledger entries are append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER ledger_entries_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_rewrite();

CREATE FUNCTION apply_customer_ledger_line() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    UPDATE accounts
       SET balance_paise = balance_paise + NEW.delta_paise
     WHERE id = NEW.account_id AND kind = 'CUSTOMER';
    RETURN NULL;
END;
$$;

CREATE TRIGGER ledger_updates_customer_balance
    AFTER INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION apply_customer_ledger_line();

CREATE FUNCTION check_ledger_posting() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    payment payments%ROWTYPE;
    account_kind TEXT;
    line_count BIGINT;
    net_paise NUMERIC;
    expected_delta BIGINT;
BEGIN
    SELECT * INTO STRICT payment FROM payments WHERE id = NEW.payment_id;
    SELECT kind INTO STRICT account_kind FROM accounts WHERE id = NEW.account_id;

    SELECT COUNT(*), SUM(delta_paise) INTO line_count, net_paise
      FROM ledger_entries
     WHERE payment_id = NEW.payment_id AND posting_type = NEW.posting_type;

    IF line_count <> 2 OR net_paise <> 0 THEN
        RAISE EXCEPTION 'A ledger posting must have two lines that sum to zero'
            USING ERRCODE = '23514';
    END IF;

    IF account_kind = 'CUSTOMER' AND NEW.account_id <> payment.sender_account_id THEN
        RAISE EXCEPTION 'A posting can only use the payment sender as a customer account'
            USING ERRCODE = '23514';
    END IF;

    expected_delta := CASE
        WHEN NEW.posting_type = 'HOLD' AND account_kind = 'CUSTOMER' THEN -payment.amount_paise
        WHEN NEW.posting_type = 'HOLD' AND account_kind = 'IN_TRANSIT' THEN payment.amount_paise
        WHEN NEW.posting_type = 'SETTLE' AND payment.state = 'PAID' AND account_kind = 'IN_TRANSIT'
            THEN -payment.amount_paise
        WHEN NEW.posting_type = 'SETTLE' AND payment.state = 'PAID' AND account_kind = 'SETTLEMENT'
            THEN payment.amount_paise
        WHEN NEW.posting_type = 'REFUND' AND payment.state = 'REFUNDED' AND account_kind = 'IN_TRANSIT'
            THEN -payment.amount_paise
        WHEN NEW.posting_type = 'REFUND' AND payment.state = 'REFUNDED' AND account_kind = 'CUSTOMER'
            THEN payment.amount_paise
    END;

    IF NEW.delta_paise IS DISTINCT FROM expected_delta THEN
        RAISE EXCEPTION 'Ledger line does not match the payment amount, account, or final state'
            USING ERRCODE = '23514';
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_posting_must_balance
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_ledger_posting();

CREATE FUNCTION check_payment_bundle() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    payment_state TEXT;
    final_posting TEXT;
    expected_final_posting TEXT;
BEGIN
    SELECT state INTO STRICT payment_state FROM payments WHERE id = NEW.id;

    IF NOT EXISTS (
        SELECT 1 FROM ledger_entries WHERE payment_id = NEW.id AND posting_type = 'HOLD'
    ) OR NOT EXISTS (SELECT 1 FROM outbox WHERE payment_id = NEW.id) THEN
        RAISE EXCEPTION 'A payment must commit with its hold and outbox row'
            USING ERRCODE = '23514';
    END IF;

    expected_final_posting := CASE payment_state WHEN 'PAID' THEN 'SETTLE' WHEN 'REFUNDED' THEN 'REFUND' END;
    SELECT posting_type INTO final_posting
      FROM ledger_entries
     WHERE payment_id = NEW.id
       AND posting_type IN ('SETTLE', 'REFUND')
       AND delta_paise < 0;

    IF final_posting IS DISTINCT FROM expected_final_posting THEN
        RAISE EXCEPTION 'A final payment state must commit with its matching ledger posting'
            USING ERRCODE = '23514';
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER payment_requires_complete_posting
    AFTER INSERT OR UPDATE OF state ON payments
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_payment_bundle();
