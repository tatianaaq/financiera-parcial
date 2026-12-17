-- Distingue las órdenes históricas de Checkout Pro de los cobros directos con Yape.
-- Las órdenes existentes conservan MERCADO_PAGO; las nuevas órdenes directas usan YAPE.
ALTER TABLE mercadopago_orders
    ADD COLUMN payment_method VARCHAR(20) NOT NULL DEFAULT 'MERCADO_PAGO';

ALTER TABLE mercadopago_orders
    ADD CONSTRAINT chk_mp_payment_method
    CHECK (payment_method IN ('MERCADO_PAGO', 'YAPE'));
