ALTER TABLE outbox
    ADD COLUMN claim_token UUID,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD CONSTRAINT outbox_claim_has_expiry CHECK ((claim_token IS NULL) = (lease_until IS NULL));

CREATE INDEX outbox_ready_to_dispatch ON outbox (id) WHERE sent_at IS NULL;
