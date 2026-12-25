-- A billing token cut can now be owed by a cancelled or released job, not only a completed one.
-- reason says which event owes it. Additive: existing rows and older pods keep working because the
-- column has a default.
ALTER TABLE billing_token_cut
    ADD COLUMN reason VARCHAR(16) NOT NULL DEFAULT 'COMPLETED'
        CHECK (reason IN ('COMPLETED', 'CANCELLED', 'RELEASED'));
