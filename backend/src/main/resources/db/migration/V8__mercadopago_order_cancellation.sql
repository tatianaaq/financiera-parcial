-- Permite marcar una orden mientras se consulta y cancela en Mercado Pago.
-- La orden sigue bloqueando la cuota durante todo el proceso de cancelación.
ALTER TABLE mercadopago_orders
    DROP CONSTRAINT chk_mp_order_status;

ALTER TABLE mercadopago_orders
    ADD CONSTRAINT chk_mp_order_status
    CHECK (status IN (
        'CREATING',
        'PENDING',
        'PROCESSING',
        'CANCELING',
        'PAID',
        'FAILED',
        'CANCELED',
        'EXPIRED',
        'REFUNDED'
    ));

DROP INDEX IF EXISTS uq_mp_active_installment;

CREATE UNIQUE INDEX uq_mp_active_installment
    ON mercadopago_orders(installment_id)
    WHERE status IN ('CREATING', 'PENDING', 'PROCESSING', 'CANCELING');
