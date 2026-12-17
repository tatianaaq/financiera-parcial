
package pe.financiera.prestamos;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "mercadopago_orders")
class MercadoPagoOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;

    @ManyToOne(optional = false)
    Loan loan;

    @ManyToOne(optional = false)
    Installment installment;

    @ManyToOne(optional = false)
    @JoinColumn(name = "created_by_id")
    AppUser createdBy;

    @Column(name = "external_reference",
            nullable = false, unique = true, length = 64)
    String externalReference;

    @Column(name = "idempotency_key",
            nullable = false, unique = true, length = 128)
    String idempotencyKey;

    @Column(name = "mercadopago_order_id",
            unique = true, length = 100)
    String mercadoPagoOrderId;

    @Column(name = "checkout_url", columnDefinition = "text")
    String checkoutUrl;

    @Column(nullable = false, precision = 15, scale = 2)
    BigDecimal amount;
    @Column(name = "payer_email", length = 128)
    String payerEmail;

    @Column(nullable = false, length = 3)
    String currency = "PEN";

    @Column(name = "payment_method", nullable = false, length = 20)
    String paymentMethod = "MERCADO_PAGO";

    @Column(nullable = false, length = 20)
    String status = "CREATING";

    @OneToOne
    @JoinColumn(name = "payment_id")
    Payment payment;

    @Column(name = "created_at", nullable = false, updatable = false)
    Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    Instant updatedAt = Instant.now();

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
