-- Billing's consume call now needs the token amount, and a retry must send the amount of the first
-- attempt, so each row keeps it. SOS writes it from BILLING_TOKEN_AMOUNT_* per reason. Rows that
-- already exist get the current value for their reason (Flyway placeholders, from the env).
-- Nullable: a pod still on the old code inserts without it.
ALTER TABLE billing_token_cut ADD COLUMN amount INTEGER;
UPDATE billing_token_cut
SET amount = CASE reason
                 WHEN 'COMPLETED' THEN ${amount-completed}
                 WHEN 'CANCELLED' THEN ${amount-cancelled}
                 ELSE ${amount-released}
    END;
