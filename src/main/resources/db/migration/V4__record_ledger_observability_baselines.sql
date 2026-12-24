ALTER TABLE accounts ADD COLUMN opening_balance_paise BIGINT;

-- For accounts created before this migration, recover their opening balance
-- from the current balance and their recorded history.
UPDATE accounts AS a
SET opening_balance_paise = a.balance_paise - COALESCE((
    SELECT SUM(e.delta_paise) FROM ledger_entries AS e WHERE e.account_id = a.id
), 0)
WHERE a.kind = 'CUSTOMER';

ALTER TABLE accounts ADD CONSTRAINT accounts_valid_opening_balance CHECK (
    (kind = 'CUSTOMER' AND opening_balance_paise IS NOT NULL AND opening_balance_paise >= 0)
    OR (kind IN ('IN_TRANSIT', 'SETTLEMENT') AND opening_balance_paise IS NULL)
);

CREATE FUNCTION preserve_opening_balance() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.opening_balance_paise := NEW.balance_paise;
    ELSIF NEW.opening_balance_paise IS DISTINCT FROM OLD.opening_balance_paise THEN
        RAISE EXCEPTION 'The opening balance is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER accounts_preserve_opening_balance
    BEFORE INSERT OR UPDATE OF opening_balance_paise ON accounts
    FOR EACH ROW EXECUTE FUNCTION preserve_opening_balance();

ALTER TABLE payments ADD COLUMN unknown_since TIMESTAMPTZ;

UPDATE payments SET unknown_since = created_at WHERE state = 'UNKNOWN';
