-- La mora académica del 1% diario debe estar activa para todas las sedes,
-- tanto en cuotas existentes como en las que se creen a partir de ahora.
ALTER TABLE installments
    ALTER COLUMN late_fee_enabled SET DEFAULT TRUE;

UPDATE installments
SET late_fee_enabled = TRUE
WHERE late_fee_enabled = FALSE;
