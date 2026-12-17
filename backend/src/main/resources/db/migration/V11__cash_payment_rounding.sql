ALTER TABLE payments
    ADD COLUMN cash_rounding_adjustment numeric(3,2) NOT NULL DEFAULT 0
    CHECK (cash_rounding_adjustment >= 0 AND cash_rounding_adjustment < 0.10);
