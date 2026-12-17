package pe.financiera.prestamos;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.databind.JsonNode;

record MercadoPagoCheckoutResponse(
        Long orderId,
        Long loanId,
        Long installmentId,
        BigDecimal amount,
        String status,
        String checkoutUrl
) {}

class MercadoPagoOrderConflictException extends RuntimeException {
    MercadoPagoOrderConflictException(String message) {
        super(message);
    }
}

class MercadoPagoCheckoutException extends IllegalStateException {
    MercadoPagoCheckoutException(String message) {
        super(message);
    }
}

@Service
class MercadoPagoService {
    private static final Logger log = LoggerFactory.getLogger(MercadoPagoService.class);

    private static final List<String> ACTIVE_STATUSES =
            List.of("CREATING", "PENDING", "PROCESSING", "CANCELING");

    private final InstallmentRepository installments;
    private final MercadoPagoOrderRepository orders;
    private final MercadoPagoClient mercadoPagoClient;
    private final PaymentService paymentService;
    private final TransactionTemplate transactions;

    MercadoPagoService(
            InstallmentRepository installments,
            MercadoPagoOrderRepository orders,
            MercadoPagoClient mercadoPagoClient,
            PaymentService paymentService,
            PlatformTransactionManager transactionManager
    ) {
        this.installments = installments;
        this.orders = orders;
        this.mercadoPagoClient = mercadoPagoClient;
        this.paymentService = paymentService;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    MercadoPagoCheckoutResponse createOrder(
            Long installmentId,
            BigDecimal requestedAmount,
            String payerEmail,
            AppUser actor
    ) {
        mercadoPagoClient.requireAccessToken();
        String normalizedPayerEmail = payerEmail == null ? "" : payerEmail.trim();
        PreparedOrder prepared = transactions.<PreparedOrder>execute(
                status -> prepareOrder(installmentId, requestedAmount, normalizedPayerEmail, actor)
        );

        if (prepared == null) {
            throw new IllegalStateException("No se pudo preparar la orden de pago.");
        }

        // Una orden anterior con otro importe debe resolverse en Mercado Pago,
        // no borrarse de la base de datos ni reutilizarse con un monto distinto.
        if (prepared.requiresCancellation()) {
            cancelPreviousOrder(prepared);
            // La orden anterior ya quedó cancelada o terminal. Se vuelve a validar
            // el saldo y se crea una orden nueva con el importe solicitado.
            return createOrder(installmentId, requestedAmount, normalizedPayerEmail, actor);
        }

        if (prepared.checkoutUrl() != null && !prepared.checkoutUrl().isBlank()) {
            return response(prepared);
        }

        MercadoPagoOrderResult result;
        try {
            // La llamada HTTP se realiza fuera de la transacción de PostgreSQL.
            // Los reintentos de creación conservan la misma referencia e idempotencia.
            result = mercadoPagoClient.createCheckoutOrder(
                    prepared.externalReference(),
                    prepared.amount(),
                    prepared.title(),
                    prepared.description(),
                    prepared.payerEmail(),
                    prepared.idempotencyKey()
            );
        } catch (RestClientResponseException e) {
            String requestId = e.getResponseHeaders() != null
                    ? e.getResponseHeaders().getFirst("x-request-id") : null;
            int providerStatus = e.getStatusCode().value();
            String errorCode = mercadoPagoClient.checkoutErrorCode(e);
            log.warn("Mercado Pago rechazó la creación de la orden: http_status={}, code={}, request_id={}",
                    providerStatus, errorCode, requestId);
            if (providerStatus == 401 || providerStatus == 403) {
                throw new MercadoPagoCheckoutException(
                        "Mercado Pago rechazó las credenciales del servicio. Contacta al administrador."
                );
            }
            if (providerStatus == 400 && !"unknown".equals(errorCode)
                    && !"invalid_credentials".equals(errorCode)) {
                markRejectedCheckout(prepared.orderId());
                String message = "invalid_email_for_sandbox".equals(errorCode)
                        ? "El entorno de prueba de Mercado Pago requiere el correo de un comprador de prueba."
                        : "Mercado Pago rechazó los datos de la orden (" + errorCode + ").";
                throw new MercadoPagoCheckoutException(message);
            }
            throw new MercadoPagoCheckoutException(
                    "Mercado Pago no pudo generar el enlace (HTTP " + providerStatus
                            + "). Reintenta para recuperar la misma orden."
            );
        } catch (RestClientException e) {
            log.warn("No se pudo conectar con Mercado Pago para crear la orden: {}", e.getClass().getSimpleName());
            throw new IllegalStateException(
                    "No se pudo confirmar la respuesta de Mercado Pago. Reintenta la operación.", e
            );
        }

        MercadoPagoCheckoutResponse saved = transactions.<MercadoPagoCheckoutResponse>execute(
                status -> saveCheckoutResult(prepared.orderId(), result)
        );
        if (saved == null) {
            throw new IllegalStateException(
                    "Mercado Pago creó la orden, pero no se pudo guardar su respuesta."
            );
        }
        return saved;
    }

    private void markRejectedCheckout(Long orderId) {
        transactions.executeWithoutResult(status -> orders.findByIdForUpdate(orderId)
                .filter(order -> "CREATING".equals(order.status) && order.mercadoPagoOrderId == null)
                .ifPresent(order -> {
                    order.status = "FAILED";
                    orders.save(order);
                }));
    }

    private PreparedOrder prepareOrder(
            Long installmentId,
            BigDecimal requestedAmount,
            String payerEmail,
            AppUser actor
    ) {
        if (actor == null || !"ADVISOR".equals(actor.role)) {
            throw new AccessDeniedException("Solo un asesor puede generar enlaces de pago.");
        }
        if (actor.agency == null || !actor.agency.enabled) {
            throw new IllegalArgumentException("El asesor no tiene una sucursal habilitada.");
        }

        Installment installment = installments.findByIdForUpdate(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada."));
        Loan loan = installment.loan;

        if (loan.agency == null || !loan.agency.id.equals(actor.agency.id)) {
            throw new AccessDeniedException(
                    "No puedes generar pagos para préstamos de otra sucursal."
            );
        }

        var today = LoanCalendar.todayInLima();
        String loanStatus = LoanCollectionStatus.forLoan(loan, installments.findByLoanIdOrderByNumber(loan.id), today);
        if (!"ACTIVO".equals(loanStatus)) {
            throw new IllegalArgumentException("El préstamo no está habilitado para generar un nuevo QR de pago.");
        }
        BigDecimal balance = installment.outstandingOn(today);
        if (balance == null || balance.signum() <= 0) {
            throw new IllegalArgumentException("Esta cuota ya se encuentra pagada.");
        }
        balance = balance.setScale(2, RoundingMode.HALF_UP);

        if (requestedAmount == null) {
            throw new IllegalArgumentException("Ingresa el importe que deseas cobrar.");
        }
        BigDecimal amount = requestedAmount.setScale(2, RoundingMode.HALF_UP);
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("El importe debe ser mayor que cero.");
        }
        if (amount.compareTo(balance) > 0) {
            throw new IllegalArgumentException(
                    "El importe no puede superar el saldo pendiente de la cuota."
            );
        }

        // Un pago procesado sin Payment local todavía debe reconciliarse por webhook.
        // Evita emitir otro QR mientras el sistema no haya registrado ese abono.
        if (orders.existsByInstallment_IdAndStatusAndPaymentIsNull(installment.id, "PAID")) {
            throw new MercadoPagoOrderConflictException(
                    "Mercado Pago ya procesó un pago de esta cuota. Espera la sincronización del pago antes de generar otro QR."
            );
        }

        var existing = orders.findFirstByInstallment_IdAndStatusInOrderByCreatedAtDesc(
                installment.id, ACTIVE_STATUSES
        );

        if (existing.isPresent()) {
            MercadoPagoOrder previous = existing.get();

            // Cierra intentos antiguos sin correo que nunca devolvieron un checkout.
            if (previous.payerEmail == null && previous.mercadoPagoOrderId == null && previous.checkoutUrl == null) {
                previous.status = "FAILED";
                orders.saveAndFlush(previous);
            } else {
                boolean amountChanged = previous.amount.compareTo(amount) != 0;
                boolean emailChanged = previous.payerEmail == null
                        || !previous.payerEmail.equalsIgnoreCase(payerEmail);

                if ("CANCELING".equals(previous.status)) {
                    if (previous.mercadoPagoOrderId == null || previous.mercadoPagoOrderId.isBlank()) {
                        throw new MercadoPagoOrderConflictException(
                                "La orden anterior está en proceso de cancelación y aún no tiene identificador de Mercado Pago. Reintenta en unos momentos."
                        );
                    }
                    return preparedForCancellation(previous);
                }

                if (amountChanged || emailChanged) {
                    if (previous.mercadoPagoOrderId == null || previous.mercadoPagoOrderId.isBlank()) {
                        throw new MercadoPagoOrderConflictException(
                                "La orden anterior todavía se está creando. Espera su confirmación antes de cambiar el importe o el correo."
                        );
                    }

                    previous.status = "CANCELING";
                    orders.saveAndFlush(previous);
                    return preparedForCancellation(previous);
                }

                // Reutiliza el checkout o reintenta con la misma clave y el mismo correo.
                return new PreparedOrder(
                        previous.id, loan.id, installment.id, previous.amount, previous.payerEmail,
                        previous.status, previous.checkoutUrl, previous.externalReference,
                        previous.idempotencyKey, titleFor(installment, loan),
                        descriptionFor(installment, loan), false, previous.mercadoPagoOrderId
                );
            }
        }
        String externalReference = "mp_" + UUID.randomUUID().toString().replace("-", "");
        String idempotencyKey = MercadoPagoClient.newIdempotencyKey();

        MercadoPagoOrder order = new MercadoPagoOrder();
        order.loan = loan;
        order.installment = installment;
        order.createdBy = actor;
        order.externalReference = externalReference;
        order.idempotencyKey = idempotencyKey;
        order.amount = amount;
        order.payerEmail = payerEmail;
        order.currency = "PEN";
        order.status = "CREATING";
        orders.saveAndFlush(order);

        return new PreparedOrder(
                order.id, loan.id, installment.id, amount, payerEmail, order.status, null,
                externalReference, idempotencyKey, titleFor(installment, loan),
                descriptionFor(installment, loan), false, null
        );
    }

    private PreparedOrder preparedForCancellation(MercadoPagoOrder order) {
        return new PreparedOrder(
                order.id, order.loan.id, order.installment.id, order.amount, order.payerEmail,
                order.status, order.checkoutUrl, order.externalReference,
                order.idempotencyKey, titleFor(order.installment, order.loan),
                descriptionFor(order.installment, order.loan), true,
                order.mercadoPagoOrderId
        );
    }

    private void cancelPreviousOrder(PreparedOrder prepared) {
        JsonNode remote;
        try {
            remote = mercadoPagoClient.getOrder(prepared.mercadoPagoOrderId());
        } catch (RestClientException e) {
            throw new IllegalStateException(
                    "No se pudo consultar la orden anterior en Mercado Pago. No se generó otro QR.", e
            );
        }

        String remoteStatus = remote.path("status").asText("").toLowerCase();
        switch (remoteStatus) {
            case "created", "action_required" -> {
                JsonNode canceled;
                try {
                    canceled = mercadoPagoClient.cancelOrder(
                            prepared.mercadoPagoOrderId(),
                            MercadoPagoClient.cancellationIdempotencyKey(prepared.externalReference())
                    );
                } catch (RestClientException e) {
                    throw new IllegalStateException(
                            "Mercado Pago no pudo cancelar la orden anterior. No se generó otro QR.", e
                    );
                }
                if (!"canceled".equalsIgnoreCase(canceled.path("status").asText())) {
                    throw new IllegalStateException(
                            "Mercado Pago no confirmó la cancelación de la orden anterior."
                    );
                }
                updateLocalOrderStatus(prepared.orderId(), "CANCELED");
            }
            case "canceled" -> updateLocalOrderStatus(prepared.orderId(), "CANCELED");
            case "expired" -> updateLocalOrderStatus(prepared.orderId(), "EXPIRED");
            case "failed" -> updateLocalOrderStatus(prepared.orderId(), "FAILED");
            case "processed" -> {
                updateLocalOrderStatus(prepared.orderId(), "PAID");
                throw new MercadoPagoOrderConflictException(
                        "La orden anterior ya fue procesada por Mercado Pago. Espera la sincronización del pago antes de generar otro QR."
                );
            }
            case "processing" -> {
                updateLocalOrderStatus(prepared.orderId(), "PROCESSING");
                throw new MercadoPagoOrderConflictException(
                        "El pago anterior todavía está en proceso. No se puede generar otro QR para esta cuota."
                );
            }
            default -> {
                // Estados no reconocidos se mantienen bloqueados para no arriesgar
                // un segundo cobro. Se revisarán al completar el webhook.
                updateLocalOrderStatus(prepared.orderId(), "PROCESSING");
                throw new MercadoPagoOrderConflictException(
                        "La orden anterior tiene un estado que todavía no puede reemplazarse. No se generó otro QR."
                );
            }
        }
    }

    private void updateLocalOrderStatus(Long orderId, String newStatus) {
        transactions.executeWithoutResult(status -> {
            MercadoPagoOrder order = orders.findByIdForUpdate(orderId)
                    .orElseThrow(() -> new IllegalStateException("No se encontró la orden local."));
            order.status = newStatus;
            orders.save(order);
        });
    }

    private MercadoPagoCheckoutResponse saveCheckoutResult(
            Long orderId,
            MercadoPagoOrderResult result
    ) {
        MercadoPagoOrder order = orders.findByIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalStateException(
                        "No se encontró la orden local que se debe actualizar."
                ));

        if (!"CREATING".equals(order.status)) {
            return new MercadoPagoCheckoutResponse(
                    order.id, order.loan.id, order.installment.id,
                    order.amount, order.status, order.checkoutUrl
            );
        }

        order.mercadoPagoOrderId = result.id();
        order.checkoutUrl = result.checkoutUrl();
        order.status = "PENDING";
        orders.save(order);

        return new MercadoPagoCheckoutResponse(
                order.id, order.loan.id, order.installment.id,
                order.amount, order.status, order.checkoutUrl
        );
    }

    
public void processWebhookEvent(JsonNode payload) {
    if (payload == null) {
        return;
    }

    if (!"order".equalsIgnoreCase(payload.path("type").asText())) {
        return;
    }

    String resourceId = payload.path("data").path("id").asText("");

    if (resourceId.isBlank()) {
        throw new IllegalArgumentException(
                "La notificación no contiene una orden válida."
        );
    }

    JsonNode remoteOrder = mercadoPagoClient.getOrder(resourceId);

    String externalRef = remoteOrder.path("external_reference").asText("");
    String remoteId = remoteOrder.path("id").asText("");
    String mpStatus = remoteOrder.path("status").asText("");
    String statusDetail = remoteOrder.path("status_detail").asText("");
    String currency = remoteOrder.path("currency_id").asText("");

    if (!resourceId.equals(remoteId) || externalRef.isBlank()) {
        throw new IllegalStateException(
                "No se pudo verificar la identidad de la orden."
        );
    }

    MercadoPagoOrder initial = orders
            .findByExternalReference(externalRef)
            .orElseThrow(() -> new IllegalArgumentException(
                    "No se encontró la orden local."
            ));

    Long localOrderId = initial.id;
    Long installmentId = initial.installment.id;

    transactions.executeWithoutResult(transaction -> {

        installments.findByIdForUpdate(installmentId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Cuota no encontrada."
                ));

        MercadoPagoOrder order = orders.findByIdForUpdate(localOrderId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Orden local no encontrada."
                ));

        if (order.mercadoPagoOrderId != null
                && !resourceId.equals(order.mercadoPagoOrderId)) {
            throw new IllegalStateException(
                    "El identificador remoto no coincide."
            );
        }

        if (!order.currency.equals(currency)) {
            throw new IllegalStateException(
                    "La moneda de la operación no coincide."
            );
        }

        BigDecimal remoteAmount;

        try {
            remoteAmount = new BigDecimal(
                    remoteOrder.path("total_amount").asText()
            );
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "Importe remoto inválido.", e
            );
        }

        if (remoteAmount.compareTo(order.amount) != 0) {
            throw new IllegalStateException(
                    "El importe no coincide con la orden local."
            );
        }

        // Evitar el registro duplicado de un pago.
        if (order.payment != null) {
            if ("refunded".equals(mpStatus)
                    || "partially_refunded".equals(statusDetail)) {
                log.warn("Orden {} requiere revisar un reembolso.", resourceId);
            }
            return;
        }

        order.mercadoPagoOrderId = resourceId;

        if ("processed".equals(mpStatus)
                && "accredited".equals(statusDetail)) {

            BigDecimal paidAmount;

            try {
                paidAmount = new BigDecimal(
                        remoteOrder.path("total_paid_amount").asText()
                );
            } catch (NumberFormatException e) {
                throw new IllegalStateException(
                        "Importe acreditado inválido.", e
                );
            }

            if (paidAmount.compareTo(order.amount) != 0) {
                throw new IllegalStateException(
                        "El importe acreditado no coincide."
                );
            }

            paymentService.processApprovedMercadoPagoOrder(
                    order,
                    paidAmount,
                    resourceId
            );

        } else if ("failed".equals(mpStatus)) {
            order.status = "FAILED";

        } else if ("canceled".equals(mpStatus)) {
            order.status = "CANCELED";

        } else if ("expired".equals(mpStatus)) {
            order.status = "EXPIRED";

        } else if ("processing".equals(mpStatus)) {
            order.status = "PROCESSING";
        }

        orders.save(order);
    });
}

    private MercadoPagoOrder findOrder(String mpOrderId, String externalRef) {
        return orders.findAll().stream()
                .filter(o -> (mpOrderId != null && !mpOrderId.isBlank() && mpOrderId.equals(o.mercadoPagoOrderId))
                        || (externalRef != null && !externalRef.isBlank() && externalRef.equals(o.externalReference)))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Orden de Mercado Pago no encontrada: " + mpOrderId
                ));
    }

    private String titleFor(Installment installment, Loan loan) {
        return "Cuota " + installment.number + " - Préstamo #" + loan.id;
    }

    private String descriptionFor(Installment installment, Loan loan) {
        return "Pago de la cuota " + installment.number + " del préstamo #" + loan.id;
    }

    private MercadoPagoCheckoutResponse response(PreparedOrder order) {
        return new MercadoPagoCheckoutResponse(
                order.orderId(), order.loanId(), order.installmentId(),
                order.amount(), order.status(), order.checkoutUrl()
        );
    }

    private record PreparedOrder(
            Long orderId,
            Long loanId,
            Long installmentId,
            BigDecimal amount,
            String payerEmail,
            String status,
            String checkoutUrl,
            String externalReference,
            String idempotencyKey,
            String title,
            String description,
            boolean requiresCancellation,
            String mercadoPagoOrderId
    ) {}
}
