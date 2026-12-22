-- Billing token cuts owed by completed SOS jobs: two rows per completion (customer, mechanic),
-- written in the same transaction as COMPLETED, so a cut can no longer be lost between the commit
-- and the call to Billing. BillingTokenCutter cuts them right after the commit and its retry sweep
-- picks up any still DUE. request_id is made once and sent on every retry; Billing never cuts the
-- same id twice. Additive: older pods never read or write this table.
CREATE TABLE billing_token_cut (
    request_id      VARCHAR(80)  PRIMARY KEY,
    sos_id          UUID         NOT NULL REFERENCES sos_request (sos_id),
    side            VARCHAR(16)  NOT NULL CHECK (side IN ('CUSTOMER', 'MECHANIC')),
    billed_id       UUID         NOT NULL,
    state           VARCHAR(16)  NOT NULL
                    CHECK (state IN ('DUE', 'CUT', 'REFUSED', 'SKIPPED', 'GAVE_UP')),
    attempts        INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(6) NOT NULL,
    last_error      VARCHAR(300),
    created_at      TIMESTAMP(6) NOT NULL,
    done_at         TIMESTAMP(6)
);

-- The sweep's query: DUE rows whose next attempt is due, earliest first.
CREATE INDEX idx_billing_token_cut_due ON billing_token_cut (next_attempt_at) WHERE state = 'DUE';
