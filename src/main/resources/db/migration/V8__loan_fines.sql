-- Overdue and lost-copy fines in Philippine pesos.
-- A fine is frozen on the loan when it is returned or marked lost, so later rate or replacement-cost
-- changes never rewrite what a borrower already owes. Active loans have no stored fine; theirs accrues live.
-- Existing closed loans keep NULL, which the application treats as no fine.
ALTER TABLE loans
    ADD COLUMN fine_amount NUMERIC(10, 2) NULL,
    ADD COLUMN fine_settled_at TIMESTAMP NULL,
    ADD COLUMN fine_settled_by_user_id BIGINT NULL REFERENCES users(id) ON DELETE RESTRICT,
    ADD COLUMN fine_settlement VARCHAR(16) NULL,
    ADD CONSTRAINT chk_loan_fine_non_negative
        CHECK (fine_amount IS NULL OR fine_amount >= 0),
    ADD CONSTRAINT chk_loan_fine_only_when_closed
        CHECK (fine_amount IS NULL OR status <> 'ACTIVE'),
    ADD CONSTRAINT chk_loan_fine_settlement_fields
        CHECK (
            (fine_settled_at IS NULL
                AND fine_settled_by_user_id IS NULL
                AND fine_settlement IS NULL)
            OR
            -- Explicit IS NOT NULL checks: a CHECK whose expression is NULL passes, so
            -- `fine_amount > 0` alone would accept a settlement with no fine at all.
            (fine_settled_at IS NOT NULL
                AND fine_settled_by_user_id IS NOT NULL
                AND fine_settlement IS NOT NULL
                AND fine_settlement IN ('PAID', 'WAIVED')
                AND fine_amount IS NOT NULL
                AND fine_amount > 0)
        );
