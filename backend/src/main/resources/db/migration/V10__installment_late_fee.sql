ALTER TABLE installments
    ADD COLUMN late_fee_enabled boolean NOT NULL DEFAULT false,
    ADD COLUMN late_fee_balance numeric(19,2) NOT NULL DEFAULT 0 CHECK (late_fee_balance >= 0),
    ADD COLUMN late_fee_paid numeric(19,2) NOT NULL DEFAULT 0 CHECK (late_fee_paid >= 0),
    ADD COLUMN late_fee_resume_on date;

ALTER TABLE payment_allocations
    ADD COLUMN late_fee_amount numeric(19,2) NOT NULL DEFAULT 0 CHECK (late_fee_amount >= 0);
