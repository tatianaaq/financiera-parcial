package pe.financiera.prestamos;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.time.Instant;
import java.time.Duration;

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

record MercadoPagoOrderStatusResponse(
        Long orderId,
        String status,
        boolean paid,
        BigDecimal amount,
        String message
) {}

record MercadoPagoYapePaymentResponse(
        Long orderId,
        Long loanId,
        Long installmentId,
        BigDecimal amount,
        String status,
        boolean approved,
        String message
) {}

class MercadoPagoPaymentRejectedException extends RuntimeException {
    MercadoPagoPaymentRejectedException(String message) {
        super(message);
    }
}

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


    /**
     * Cobra con Yape mediante Checkout API / Orders en modo automático.
     * El monto de pago completo siempre se vuelve a calcular en el backend.
     */
    MercadoPagoYapePaymentResponse createYapePayment(
            Long installmentId,
            Boolean partial,
            BigDecimal requestedPartialAmount,
            String payerEmail,
            String phoneNumber,
            String yapeToken,
            AppUser actor
    ) {
        mercadoPagoClient.requireAccessToken();

        String normalizedEmail = payerEmail == null ? "" : payerEmail.trim();
        String normalizedPhone = phoneNumber == null ? "" : phoneNumber.replaceAll("\\D", "");
        if (!normalizedPhone.matches("\\d{9}")) {
            throw new IllegalArgumentException("El celular asociado a Yape debe tener exactamente 9 dígitos.");
        }
        if (yapeToken == null || yapeToken.isBlank()) {
            throw new IllegalArgumentException("No se pudo generar el token seguro de Yape. Solicita un nuevo código.");
        }
        if (partial == null) {
            throw new IllegalArgumentException("Indica si el pago es completo o parcial.");
        }

        YapePreparation preparation = transactions.execute(status ->
                prepareYapeOrder(
                        installmentId, partial, requestedPartialAmount,
                        normalizedEmail, normalizedPhone, actor
                )
        );
        if (preparation == null) {
            throw new IllegalStateException("No se pudo preparar el pago con Yape.");
        }

        if (preparation.previousOrderToCancel() != null) {
            // Si existe un QR antiguo pendiente, se cancela en Mercado Pago
            // antes de abrir una orden Yape para la misma cuota.
            cancelPreviousOrder(preparation.previousOrderToCancel());
            return createYapePayment(
                    installmentId, partial, requestedPartialAmount,
                    normalizedEmail, normalizedPhone, yapeToken, actor
            );
        }

        PreparedYapeOrder prepared = preparation.yapeOrder();
        if (prepared.existing()) {
            JsonNode existingRemote = null;
            boolean lookupSucceeded = false;
            try {
                if (prepared.mercadoPagoOrderId() != null && !prepared.mercadoPagoOrderId().isBlank()) {
                    existingRemote = mercadoPagoClient.getOrder(prepared.mercadoPagoOrderId());
                } else {
                    existingRemote = mercadoPagoClient.findOrderByExternalReference(
                            prepared.externalReference(), prepared.createdAt()
                    );
                }
                lookupSucceeded = true;
            } catch (RestClientException e) {
                log.warn("No se pudo reconciliar una orden Yape existente: local_order_id={}, error={}",
                        prepared.orderId(), e.getClass().getSimpleName());
            }
            if (existingRemote == null || existingRemote.isMissingNode() || existingRemote.isNull()) {
                // Solo liberar si la búsqueda al proveedor respondió correctamente,
                // no encontró la referencia y ya venció el margen de creación.
                if (lookupSucceeded && markUnresolvedOrderFailed(prepared.orderId())) {
                    return yapeResponse(prepared, "FAILED", false,
                            "No se encontró la orden anterior en Mercado Pago. El intento quedó cerrado; solicita un nuevo código Yape para volver a pagar.");
                }
                return yapeResponse(prepared, "CREATING", false,
                        "Hay un intento Yape anterior que todavía se está verificando. No vuelvas a enviar el pago; consulta su estado en unos momentos.");
            }
            return finishYapeOrder(prepared, existingRemote);
        }

        JsonNode remoteOrder;
        try {
            remoteOrder = mercadoPagoClient.createYapeOrder(
                    prepared.externalReference(),
                    prepared.amount(),
                    prepared.payerEmail(),
                    prepared.phoneNumber(),
                    yapeToken,
                    prepared.idempotencyKey()
            );
        } catch (RestClientResponseException e) {
            int providerStatus = e.getStatusCode().value();
            String providerCode = mercadoPagoClient.checkoutErrorCode(e);
            String requestId = e.getResponseHeaders() != null
                    ? e.getResponseHeaders().getFirst("x-request-id") : null;
            log.warn("Mercado Pago respondió al intento Yape: http_status={}, code={}, request_id={}",
                    providerStatus, providerCode, requestId);

            // Antes de dar por fallido el intento, buscar si Mercado Pago llegó
            // a crear la order. Esto evita un segundo cobro tras un timeout/proxy.
            JsonNode recovered = findRemoteYapeOrder(prepared);
            if (recovered != null) {
                return finishYapeOrder(prepared, recovered);
            }

            if (providerStatus >= 400 && providerStatus < 500) {
                markYapeOrderFailed(prepared.orderId());
                if (providerStatus == 401 || providerStatus == 403) {
                    throw new MercadoPagoCheckoutException(
                            "Mercado Pago rechazó las credenciales del backend. Revisa el Access Token configurado en Render."
                    );
                }
                if (providerStatus == 429) {
                    throw new MercadoPagoPaymentRejectedException(
                            "Mercado Pago recibió demasiados intentos. Espera antes de solicitar un nuevo código Yape."
                    );
                }
                throw new MercadoPagoPaymentRejectedException(
                        "Yape no aprobó el intento. Verifica el celular y el código de aprobación, solicita un OTP nuevo y vuelve a intentar."
                );
            }

            // Un 5xx puede ocurrir después de que el proveedor haya procesado
            // la solicitud. Se conserva CREATING para impedir duplicados.
            return yapeResponse(prepared, "CREATING", false,
                    "No se pudo confirmar la respuesta de Mercado Pago. El intento quedó en verificación para evitar un cobro duplicado. Consulta su estado antes de volver a intentar.");
        } catch (RestClientException e) {
            log.warn("No se pudo confirmar la respuesta de la orden Yape: local_order_id={}, error={}",
                    prepared.orderId(), e.getClass().getSimpleName());
            JsonNode recovered = findRemoteYapeOrder(prepared);
            if (recovered != null) {
                return finishYapeOrder(prepared, recovered);
            }
            return yapeResponse(prepared, "CREATING", false,
                    "La conexión se interrumpió durante el cobro. El intento quedó en verificación para evitar duplicados. Consulta su estado antes de volver a intentar.");
        }

        return finishYapeOrder(prepared, remoteOrder);
    }

    private YapePreparation prepareYapeOrder(
            Long installmentId,
            Boolean partial,
            BigDecimal requestedPartialAmount,
            String payerEmail,
            String phoneNumber,
            AppUser actor
    ) {
        if (!isAdvisor(actor) || !actor.enabled) {
            throw new AccessDeniedException("Solo un asesor habilitado puede registrar pagos con Yape.");
        }
        if (actor.agency == null || !actor.agency.enabled) {
            throw new AccessDeniedException("El asesor no tiene una sucursal habilitada.");
        }

        Installment installment = installments.findByIdForUpdate(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada."));
        Loan loan = installment.loan;

        if (!isLoanPayable(LoanCollectionStatus.forLoan(
                loan, installments.findByLoanIdOrderByNumber(loan.id), LoanCalendar.todayInLima()))) {
            throw new IllegalArgumentException("El préstamo no admite nuevos pagos por su estado actual.");
        }
        if (loan.agency == null || !loan.agency.enabled) {
            throw new AccessDeniedException("La sede propietaria del préstamo no está habilitada.");
        }

        // Se conserva la regla de prioridad incluso cuando el asesor cobra
        // un préstamo que pertenece a otra sucursal.
        paymentService.validateInstallmentPriority(installment, LoanCalendar.todayInLima());

        BigDecimal balance = installment.outstandingOn(LoanCalendar.todayInLima())
                .setScale(2, RoundingMode.HALF_UP);
        if (balance.signum() <= 0) {
            throw new IllegalArgumentException("Esta cuota ya se encuentra pagada.");
        }

        BigDecimal amount;
        if (Boolean.TRUE.equals(partial)) {
            if (requestedPartialAmount == null) {
                throw new IllegalArgumentException("Ingresa el importe del abono parcial.");
            }
            if (requestedPartialAmount.stripTrailingZeros().scale() > 2) {
                throw new IllegalArgumentException("El importe debe tener como máximo dos decimales.");
            }
            amount = requestedPartialAmount.setScale(2, RoundingMode.UNNECESSARY);
        } else {
            // El pago completo se calcula aquí, nunca se confía en el importe del navegador.
            amount = balance;
        }

        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("El importe debe ser mayor que cero.");
        }
        if (amount.compareTo(balance) > 0) {
            throw new IllegalArgumentException("El abono no puede superar el saldo pendiente de la cuota.");
        }
        if (amount.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("El importe debe tener como máximo dos decimales.");
        }

        if (orders.existsByInstallment_IdAndStatusAndPaymentIsNull(installment.id, "PAID")) {
            throw new MercadoPagoOrderConflictException(
                    "Mercado Pago ya procesó un pago de esta cuota. Verifica su conciliación antes de intentar otro."
            );
        }

        var existing = orders.findFirstByInstallment_IdAndStatusInOrderByCreatedAtDesc(
                installment.id, ACTIVE_STATUSES
        );
        if (existing.isPresent()) {
            MercadoPagoOrder previous = existing.get();
            if (previous.payment != null || "PAID".equalsIgnoreCase(previous.status)) {
                throw new MercadoPagoOrderConflictException(
                        "La cuota ya tiene un pago digital confirmado."
                );
            }

            if ("YAPE".equalsIgnoreCase(previous.paymentMethod)) {
                if (previous.amount.compareTo(amount) != 0) {
                    throw new MercadoPagoOrderConflictException(
                            "Existe un intento Yape anterior en verificación con otro importe. Consulta su estado antes de crear otro cobro."
                    );
                }
                return new YapePreparation(
                        new PreparedYapeOrder(
                                previous.id, loan.id, installment.id, previous.amount,
                                previous.payerEmail, phoneNumber, previous.externalReference,
                                previous.idempotencyKey, previous.status, previous.mercadoPagoOrderId,
                                previous.createdAt, true
                        ),
                        null
                );
            }

            // Si la orden antigua no alcanzó a guardar el ID remoto, se intenta
            // recuperar por external_reference antes de bloquear indefinidamente.
            // La búsqueda/cancelación se realiza fuera de la transacción.
            return new YapePreparation(null, preparedForCancellation(previous));
        }

        String externalReference = "yape_" + UUID.randomUUID().toString().replace("-", "");
        String idempotencyKey = MercadoPagoClient.newIdempotencyKey();

        MercadoPagoOrder order = new MercadoPagoOrder();
        order.loan = loan;
        order.installment = installment;
        order.createdBy = actor;
        order.externalReference = externalReference;
        order.idempotencyKey = idempotencyKey;
        order.amount = amount;
        order.payerEmail = payerEmail;
        order.paymentMethod = "YAPE";
        order.currency = "PEN";
        order.status = "CREATING";
        orders.saveAndFlush(order);

        return new YapePreparation(
                new PreparedYapeOrder(
                        order.id, loan.id, installment.id, amount, payerEmail, phoneNumber,
                        externalReference, idempotencyKey, "CREATING", null, order.createdAt, false
                ),
                null
        );
    }

    private JsonNode findRemoteYapeOrder(PreparedYapeOrder prepared) {
        return mercadoPagoClient.findOrderByExternalReference(
                prepared.externalReference(), prepared.createdAt()
        );
    }

    private MercadoPagoYapePaymentResponse finishYapeOrder(
            PreparedYapeOrder prepared,
            JsonNode remoteOrder
    ) {
        String remoteId = remoteOrder.path("id").asText("");
        String remoteReference = remoteOrder.path("external_reference").asText("");
        if (remoteId.isBlank() || !prepared.externalReference().equals(remoteReference)) {
            throw new MercadoPagoOrderConflictException(
                    "La respuesta de Mercado Pago no coincide con la referencia de este pago. El intento quedó sin conciliar."
            );
        }

        BigDecimal expected = prepared.amount().setScale(2, RoundingMode.HALF_UP);
        boolean approved = isYapeAccredited(remoteOrder, expected);
        boolean rejected = isYapeRejected(remoteOrder);

        String nextStatus = approved ? "PROCESSING" : rejected ? "FAILED" : "PROCESSING";
        transactions.executeWithoutResult(status -> {
            MercadoPagoOrder order = orders.findByIdForUpdate(prepared.orderId())
                    .orElseThrow(() -> new IllegalArgumentException("Orden local de Yape no encontrada."));
            if (order.payment != null) return;
            if (!prepared.externalReference().equals(order.externalReference)
                    || order.amount.compareTo(expected) != 0
                    || !"YAPE".equalsIgnoreCase(order.paymentMethod)) {
                throw new IllegalStateException("La orden local no coincide con el cobro Yape.");
            }
            if (order.mercadoPagoOrderId != null && !order.mercadoPagoOrderId.equals(remoteId)) {
                throw new IllegalStateException("La orden remota ya está asociada a otro identificador.");
            }
            order.mercadoPagoOrderId = remoteId;
            order.status = approved ? "PROCESSING" : nextStatus;
            orders.save(order);
        });

        if (approved) {
            transactions.executeWithoutResult(status -> {
                MercadoPagoOrder order = orders.findByIdForUpdate(prepared.orderId())
                        .orElseThrow(() -> new IllegalArgumentException("Orden local de Yape no encontrada."));
                if (order.payment == null) {
                    paymentService.processApprovedMercadoPagoOrder(
                            order, expected, remoteId, "YAPE"
                    );
                }
                order.status = "PAID";
                orders.save(order);
            });
            return yapeResponse(prepared, "PAID", true,
                    "Yape acreditó el pago y el cronograma fue actualizado.");
        }

        if (rejected) {
            transactions.executeWithoutResult(status -> {
                MercadoPagoOrder order = orders.findByIdForUpdate(prepared.orderId())
                        .orElseThrow(() -> new IllegalArgumentException("Orden local de Yape no encontrada."));
                if (order.payment == null) {
                    order.status = "FAILED";
                    orders.save(order);
                }
            });
            return yapeResponse(prepared, "FAILED", false, yapeRejectionMessage(remoteOrder));
        }

        return yapeResponse(prepared, "PROCESSING", false,
                "Mercado Pago todavía no devuelve una acreditación definitiva. Consulta el estado antes de volver a intentar.");
    }

    private boolean isYapeAccredited(JsonNode order, BigDecimal expectedAmount) {
        if (!"processed".equalsIgnoreCase(order.path("status").asText(""))
                || !"accredited".equalsIgnoreCase(order.path("status_detail").asText(""))
                || !"PEN".equalsIgnoreCase(order.path("currency").asText(""))) {
            return false;
        }

        BigDecimal totalAmount = decimalOrNull(order.path("total_amount").asText(""));
        BigDecimal totalPaid = decimalOrNull(order.path("total_paid_amount").asText(""));
        if (!equalsMoney(totalAmount, expectedAmount) || !equalsMoney(totalPaid, expectedAmount)) {
            return false;
        }

        JsonNode payments = order.path("transactions").path("payments");
        if (!payments.isArray() || payments.isEmpty()) return false;

        for (JsonNode payment : payments) {
            JsonNode method = payment.path("payment_method");
            BigDecimal paymentAmount = decimalOrNull(payment.path("amount").asText(""));
            BigDecimal paidAmount = decimalOrNull(payment.path("paid_amount").asText(""));
            if ("processed".equalsIgnoreCase(payment.path("status").asText(""))
                    && "accredited".equalsIgnoreCase(payment.path("status_detail").asText(""))
                    && "yape".equalsIgnoreCase(method.path("id").asText(""))
                    && "debit_card".equalsIgnoreCase(method.path("type").asText(""))
                    && equalsMoney(paymentAmount, expectedAmount)
                    && equalsMoney(paidAmount, expectedAmount)) {
                return true;
            }
        }
        return false;
    }

    private boolean isYapeRejected(JsonNode order) {
        if (List.of("failed", "rejected", "canceled", "cancelled")
                .contains(order.path("status").asText("").toLowerCase(Locale.ROOT))) {
            return true;
        }
        JsonNode payments = order.path("transactions").path("payments");
        if (payments.isArray()) {
            for (JsonNode payment : payments) {
                if ("failed".equalsIgnoreCase(payment.path("status").asText(""))
                        || "rejected".equalsIgnoreCase(payment.path("status").asText(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    private String yapeRejectionMessage(JsonNode order) {
        JsonNode payments = order.path("transactions").path("payments");
        String detail = payments.isArray() && !payments.isEmpty()
                ? payments.get(0).path("status_detail").asText("")
                : order.path("status_detail").asText("");
        return switch (detail) {
            case "insufficient_amount" ->
                    "Yape rechazó el pago por fondos insuficientes.";
            case "required_call_for_authorize" ->
                    "Yape requiere autorización. Verifica el código de aprobación e intenta nuevamente.";
            case "max_attempts_exceeded" ->
                    "Se alcanzó el máximo de intentos. Espera antes de solicitar otro código.";
            case "invalid_card_token", "bad_filled_card_data" ->
                    "El código de aprobación o el celular no son válidos. Solicita un OTP nuevo.";
            case "processing_error" ->
                    "Yape no pudo procesar el pago. Inténtalo nuevamente con un código nuevo.";
            default ->
                    "Yape no aprobó el pago. Verifica el celular y solicita un nuevo código de aprobación.";
        };
    }

    private BigDecimal decimalOrNull(String value) {
        try {
            return value == null || value.isBlank() ? null : new BigDecimal(value).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean equalsMoney(BigDecimal value, BigDecimal expected) {
        return value != null && expected != null
                && value.setScale(2, RoundingMode.HALF_UP).compareTo(expected.setScale(2, RoundingMode.HALF_UP)) == 0;
    }

    private void markYapeOrderFailed(Long orderId) {
        transactions.executeWithoutResult(status -> {
            orders.findByIdForUpdate(orderId).ifPresent(order -> {
                if (order.payment == null) {
                    order.status = "FAILED";
                    orders.save(order);
                }
            });
        });
    }

    private MercadoPagoYapePaymentResponse yapeResponse(
            PreparedYapeOrder prepared,
            String status,
            boolean approved,
            String message
    ) {
        return new MercadoPagoYapePaymentResponse(
                prepared.orderId(), prepared.loanId(), prepared.installmentId(),
                prepared.amount(), status, approved, message
        );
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
            // No reutilizar un QR solo porque la base local diga PENDING.
            // La orden puede haber vencido o sido cancelada directamente en Mercado Pago.
            return validateReusableCheckout(
                    prepared, installmentId, requestedAmount, normalizedPayerEmail, actor
            );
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

    /**
     * Verifica en Mercado Pago si un checkout localmente PENDING sigue siendo pagable.
     * Si la orden venció, fue cancelada o falló, marca el estado local como terminal
     * y crea una orden nueva. Nunca genera un segundo QR si la orden ya fue procesada
     * o sigue en procesamiento.
     */
    private MercadoPagoCheckoutResponse validateReusableCheckout(
            PreparedOrder prepared,
            Long installmentId,
            BigDecimal requestedAmount,
            String normalizedPayerEmail,
            AppUser actor
    ) {
        String mercadoPagoOrderId = prepared.mercadoPagoOrderId();
        if (mercadoPagoOrderId == null || mercadoPagoOrderId.isBlank()) {
            throw new MercadoPagoOrderConflictException(
                    "La orden anterior no tiene identificador de Mercado Pago. No se reutilizó el QR; revisa el estado de la orden."
            );
        }

        final JsonNode remote;
        try {
            remote = mercadoPagoClient.getOrder(mercadoPagoOrderId);
        } catch (RestClientException e) {
            log.warn("No se pudo verificar la vigencia del checkout existente: order_id={}, error={}",
                    prepared.orderId(), e.getClass().getSimpleName());
            throw new IllegalStateException(
                    "No se pudo verificar si el QR anterior sigue vigente. No se generó ni reutilizó otro QR. Reintenta en unos momentos.", e
            );
        }

        String remoteId = remote.path("id").asText("");
        String remoteReference = remote.path("external_reference").asText("");
        String remoteStatus = remote.path("status").asText("").toLowerCase();
        String remoteStatusDetail = remote.path("status_detail").asText("").toLowerCase();
        String remoteAmountText = remote.path("total_amount").asText("");
        String remoteCurrency = remote.path("currency").asText(
                remote.path("currency_id").asText("")
        );

        if (!mercadoPagoOrderId.equals(remoteId)
                || !prepared.externalReference().equals(remoteReference)
                || remoteStatus.isBlank() || remoteAmountText.isBlank()) {
            throw new IllegalStateException(
                    "La orden consultada en Mercado Pago no coincide con el QR guardado. No se reutilizó el enlace."
            );
        }

        BigDecimal remoteAmount;
        try {
            remoteAmount = new BigDecimal(remoteAmountText).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Mercado Pago devolvió un importe inválido para el QR existente.", e);
        }
        if (remoteAmount.compareTo(prepared.amount().setScale(2, RoundingMode.HALF_UP)) != 0) {
            throw new IllegalStateException(
                    "El importe de la orden remota no coincide con el importe registrado. No se reutilizó el QR."
            );
        }
        if (!remoteCurrency.isBlank() && !"PEN".equalsIgnoreCase(remoteCurrency)) {
            throw new IllegalStateException("La orden de Mercado Pago no está expresada en soles.");
        }

        switch (remoteStatus) {
            case "created", "action_required" -> {
                // La orden continúa vigente: se puede reutilizar su checkout_url.
                return response(prepared);
            }
            case "canceled", "cancelled", "expired" -> {
                String localStatus = "expired".equals(remoteStatus)
                        || "expired".equals(remoteStatusDetail) ? "EXPIRED" : "CANCELED";
                updateLocalOrderStatus(prepared.orderId(), localStatus);
                log.info("Checkout anterior terminal; se creará uno nuevo: local_order_id={}, remote_status={}, detail={}",
                        prepared.orderId(), remoteStatus, remoteStatusDetail);
                return createOrder(installmentId, requestedAmount, normalizedPayerEmail, actor);
            }
            case "failed", "rejected" -> {
                updateLocalOrderStatus(prepared.orderId(), "FAILED");
                log.info("Checkout anterior rechazado; se creará uno nuevo: local_order_id={}, remote_status={}",
                        prepared.orderId(), remoteStatus);
                return createOrder(installmentId, requestedAmount, normalizedPayerEmail, actor);
            }
            case "processed", "paid", "approved" -> {
                // Reconciliar el pago antes de permitir otro intento para la misma cuota.
                MercadoPagoOrderStatusResponse reconciled = getOrderStatus(prepared.orderId(), actor);
                throw new MercadoPagoOrderConflictException(
                        reconciled.paid()
                                ? "La orden anterior ya fue pagada y registrada. No se generó otro QR."
                                : "Mercado Pago ya procesó la orden anterior. Espera la conciliación antes de generar otro QR."
                );
            }
            case "processing" -> {
                updateLocalOrderStatus(prepared.orderId(), "PROCESSING");
                throw new MercadoPagoOrderConflictException(
                        "El pago anterior sigue en procesamiento en Mercado Pago. No se generó otro QR para evitar un cobro duplicado."
                );
            }
            default -> throw new MercadoPagoOrderConflictException(
                    "Mercado Pago devolvió el estado '" + remoteStatus
                            + "' para el QR anterior. No se generó otro QR hasta verificar el resultado."
            );
        }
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
        if (!isAdvisor(actor) || !actor.enabled) {
            throw new AccessDeniedException("Solo un asesor habilitado puede generar enlaces de pago.");
        }
        if (actor.agency == null || !actor.agency.enabled) {
            throw new IllegalArgumentException("El asesor no tiene una sucursal habilitada.");
        }

        Installment installment = installments.findByIdForUpdate(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada."));
        Loan loan = installment.loan;

        if (!isLoanPayable(LoanCollectionStatus.forLoan(loan, installments.findByLoanIdOrderByNumber(loan.id), LoanCalendar.todayInLima()))) {
            throw new IllegalArgumentException("El préstamo no admite nuevos pagos por su estado actual.");
        }
        if (loan.agency == null || !loan.agency.enabled) {
            throw new AccessDeniedException("La sede del préstamo no está habilitada.");
        }

        // El QR tampoco puede generarse para una cuota adelantada.
        paymentService.validateInstallmentPriority(installment, LoanCalendar.todayInLima());

        BigDecimal balance = installment.outstanding();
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
                        descriptionFor(installment, loan), false, previous.mercadoPagoOrderId,
                        previous.createdAt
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
                descriptionFor(installment, loan), false, null, order.createdAt
        );
    }

    private PreparedOrder preparedForCancellation(MercadoPagoOrder order) {
        return new PreparedOrder(
                order.id, order.loan.id, order.installment.id, order.amount, order.payerEmail,
                order.status, order.checkoutUrl, order.externalReference,
                order.idempotencyKey, titleFor(order.installment, order.loan),
                descriptionFor(order.installment, order.loan), true,
                order.mercadoPagoOrderId, order.createdAt
        );
    }

    private void cancelPreviousOrder(PreparedOrder prepared) {
        String remoteOrderId = prepared.mercadoPagoOrderId();
        JsonNode remote;

        try {
            if (remoteOrderId == null || remoteOrderId.isBlank()) {
                remote = mercadoPagoClient.findOrderByExternalReference(
                        prepared.externalReference(), prepared.createdAt()
                );
                if (remote == null || remote.isNull() || remote.isMissingNode()) {
                    if (markUnresolvedOrderFailed(prepared.orderId())) {
                        log.warn("Orden local sin orden remota; se liberó tras búsqueda exacta sin resultados: local_order_id={}",
                                prepared.orderId());
                        return;
                    }
                    throw new MercadoPagoOrderConflictException(
                            "La orden anterior todavía se está creando o verificando. Espera unos minutos y vuelve a consultar; no se generó otro cobro."
                    );
                }

                remoteOrderId = validateAndAttachRemoteOrder(prepared, remote);
            } else {
                remote = mercadoPagoClient.getOrder(remoteOrderId);
                validateRemoteOrder(prepared, remote);
            }
        } catch (RestClientException e) {
            throw new IllegalStateException(
                    "No se pudo consultar la orden anterior en Mercado Pago. No se generó otro cobro.", e
            );
        }

        final String resolvedRemoteOrderId = remoteOrderId;
        String remoteStatus = remote.path("status").asText("").toLowerCase(Locale.ROOT);
        switch (remoteStatus) {
            case "created", "action_required" -> {
                JsonNode canceled;
                try {
                    canceled = mercadoPagoClient.cancelOrder(
                            resolvedRemoteOrderId,
                            MercadoPagoClient.cancellationIdempotencyKey(prepared.externalReference())
                    );
                } catch (RestClientException e) {
                    throw new IllegalStateException(
                            "Mercado Pago no pudo cancelar la orden anterior. No se generó otro cobro.", e
                    );
                }
                if (!"canceled".equalsIgnoreCase(canceled.path("status").asText())) {
                    throw new IllegalStateException(
                            "Mercado Pago no confirmó la cancelación de la orden anterior."
                    );
                }
                updateLocalOrderStatus(prepared.orderId(), "CANCELED");
            }
            case "canceled", "cancelled" -> updateLocalOrderStatus(prepared.orderId(), "CANCELED");
            case "expired" -> updateLocalOrderStatus(prepared.orderId(), "EXPIRED");
            case "failed", "rejected" -> updateLocalOrderStatus(prepared.orderId(), "FAILED");
            case "processed", "paid", "approved" -> {
                boolean accredited = "accredited".equalsIgnoreCase(
                        remote.path("status_detail").asText("")
                );
                BigDecimal paidAmount = decimalOrNull(
                        remote.path("total_paid_amount").asText("")
                );
                boolean validCurrency = "PEN".equalsIgnoreCase(
                        remote.path("currency").asText(remote.path("currency_id").asText(""))
                );
                if (accredited && validCurrency && equalsMoney(paidAmount, prepared.amount())) {
                    transactions.executeWithoutResult(status -> {
                        MercadoPagoOrder order = orders.findByIdForUpdate(prepared.orderId())
                                .orElseThrow(() -> new IllegalArgumentException("Orden local no encontrada."));
                        if (order.payment == null) {
                            paymentService.processApprovedMercadoPagoOrder(
                                    order, paidAmount, resolvedRemoteOrderId, "MERCADO_PAGO"
                            );
                        }
                        order.status = "PAID";
                        orders.save(order);
                    });
                    throw new MercadoPagoOrderConflictException(
                            "La orden anterior ya fue acreditada y registrada. No se creó otro cobro."
                    );
                }
                updateLocalOrderStatus(prepared.orderId(), "PROCESSING");
                throw new MercadoPagoOrderConflictException(
                        "Mercado Pago ya procesó la orden anterior, pero aún no se pudo validar su acreditación. No se creó otro cobro."
                );
            }
            case "processing" -> {
                updateLocalOrderStatus(prepared.orderId(), "PROCESSING");
                throw new MercadoPagoOrderConflictException(
                        "El pago anterior todavía está en proceso. No se puede generar otro cobro para esta cuota."
                );
            }
            default -> {
                updateLocalOrderStatus(prepared.orderId(), "PROCESSING");
                throw new MercadoPagoOrderConflictException(
                        "La orden anterior tiene un estado que todavía no puede reemplazarse. No se generó otro cobro hasta verificar el resultado."
                );
            }
        }
    }

    private static final Duration ORDER_CREATION_GRACE = Duration.ofMinutes(3);

    private boolean markUnresolvedOrderFailed(Long orderId) {
        Boolean released = transactions.execute(status -> {
            MercadoPagoOrder order = orders.findByIdForUpdate(orderId).orElse(null);
            if (order == null || order.payment != null
                    || (order.mercadoPagoOrderId != null && !order.mercadoPagoOrderId.isBlank())
                    || !ACTIVE_STATUSES.contains(order.status)
                    || order.createdAt == null
                    || order.createdAt.isAfter(Instant.now().minus(ORDER_CREATION_GRACE))) {
                return false;
            }
            order.status = "FAILED";
            orders.save(order);
            return true;
        });
        return Boolean.TRUE.equals(released);
    }

    private String validateAndAttachRemoteOrder(PreparedOrder prepared, JsonNode remote) {
        validateRemoteOrder(prepared, remote);
        String remoteId = remote.path("id").asText("");
        transactions.executeWithoutResult(status -> {
            MercadoPagoOrder order = orders.findByIdForUpdate(prepared.orderId())
                    .orElseThrow(() -> new IllegalArgumentException("Orden local no encontrada."));
            if (!prepared.externalReference().equals(order.externalReference)
                    || order.amount.compareTo(prepared.amount()) != 0
                    || (order.mercadoPagoOrderId != null && !order.mercadoPagoOrderId.equals(remoteId))) {
                throw new MercadoPagoOrderConflictException(
                        "La orden remota no coincide con la referencia local. Se mantiene bloqueada para revisión."
                );
            }
            order.mercadoPagoOrderId = remoteId;
            if ("CREATING".equals(order.status)) order.status = "PENDING";
            orders.save(order);
        });
        return remoteId;
    }

    private void validateRemoteOrder(PreparedOrder prepared, JsonNode remote) {
        String remoteId = remote.path("id").asText("");
        String remoteReference = remote.path("external_reference").asText("");
        BigDecimal remoteAmount = decimalOrNull(remote.path("total_amount").asText(""));
        String currency = remote.path("currency").asText(remote.path("currency_id").asText(""));
        if (remoteId.isBlank()
                || !prepared.externalReference().equals(remoteReference)
                || !equalsMoney(remoteAmount, prepared.amount())
                || (!currency.isBlank() && !"PEN".equalsIgnoreCase(currency))) {
            throw new MercadoPagoOrderConflictException(
                    "La orden encontrada en Mercado Pago no coincide con la cuota e importe locales. Se mantiene bloqueada para revisión."
            );
        }
    }

    private PreparedOrder withRemoteOrderId(PreparedOrder prepared, String remoteOrderId) {
        return new PreparedOrder(
                prepared.orderId(), prepared.loanId(), prepared.installmentId(),
                prepared.amount(), prepared.payerEmail(), prepared.status(),
                prepared.checkoutUrl(), prepared.externalReference(), prepared.idempotencyKey(),
                prepared.title(), prepared.description(), prepared.requiresCancellation(),
                remoteOrderId, prepared.createdAt()
        );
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

    
    /**
     * Consulta el estado real de una orden en Mercado Pago. El frontend nunca
     * decide por sí solo que un cobro fue exitoso: solo se devuelve paid=true
     * después de verificar la orden directamente con el proveedor y registrar
     * el pago mediante PaymentService.
     */
    public MercadoPagoOrderStatusResponse getOrderStatus(Long orderId, AppUser actor) {
        if (!isAdvisor(actor) || !actor.enabled || actor.agency == null || !actor.agency.enabled) {
            throw new AccessDeniedException("Solo un asesor habilitado puede consultar los pagos de su sucursal.");
        }

        OrderStatusSnapshot snapshot = transactions.execute(status -> {
            MercadoPagoOrder order = orders.findByIdForUpdate(orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Orden de Mercado Pago no encontrada."));
            if (order.loan == null || order.loan.agency == null) {
                throw new AccessDeniedException("No puedes consultar pagos de otra sucursal.");
            }
            return new OrderStatusSnapshot(
                    order.id,
                    order.mercadoPagoOrderId,
                    order.externalReference,
                    order.amount,
                    order.status,
                    order.payment != null,
                    order.paymentMethod,
                    order.createdAt
            );
        });

        // Solo declarar éxito si el pago local ya está asociado a la orden.
        // Un estado remoto/local PAID sin Payment todavía debe reconciliarse
        // consultando Mercado Pago; no basta con confiar en el texto del estado.
        if (snapshot.paid()) {
            return statusResponse(snapshot.orderId(), "PAID", true, snapshot.amount(),
                    "Pago confirmado por Mercado Pago.");
        }
        if (snapshot.mercadoPagoOrderId() == null || snapshot.mercadoPagoOrderId().isBlank()) {
            String local = snapshot.localStatus() == null ? "" : snapshot.localStatus().toUpperCase(Locale.ROOT);
            if (List.of("FAILED", "CANCELED", "EXPIRED").contains(local)) {
                return statusResponse(snapshot.orderId(), local, false, snapshot.amount(),
                        "El intento anterior ya está cerrado. Puedes generar un nuevo pago.");
            }
        }

        if ("YAPE".equalsIgnoreCase(snapshot.paymentMethod())) {
            JsonNode yapeOrder = null;
            boolean lookupSucceeded = false;
            try {
                if (snapshot.mercadoPagoOrderId() != null && !snapshot.mercadoPagoOrderId().isBlank()) {
                    yapeOrder = mercadoPagoClient.getOrder(snapshot.mercadoPagoOrderId());
                } else {
                    yapeOrder = mercadoPagoClient.findOrderByExternalReference(
                            snapshot.externalReference(), snapshot.createdAt()
                    );
                }
                lookupSucceeded = true;
            } catch (RestClientException e) {
                log.warn("No se pudo consultar el estado de Yape: local_order_id={}, error={}",
                        orderId, e.getClass().getSimpleName());
            }

            if (yapeOrder == null || yapeOrder.isNull() || yapeOrder.isMissingNode()) {
                if (lookupSucceeded && markUnresolvedOrderFailed(orderId)) {
                    return statusResponse(snapshot.orderId(), "FAILED", false, snapshot.amount(),
                            "No se encontró la orden en Mercado Pago. El intento quedó cerrado y puedes solicitar un nuevo OTP.");
                }
                return statusResponse(snapshot.orderId(), snapshot.localStatus(), false,
                        snapshot.amount(),
                        "El intento Yape continúa en verificación. No vuelvas a enviar el pago todavía.");
            }

            PreparedYapeOrder prepared = new PreparedYapeOrder(
                    snapshot.orderId(), null, null, snapshot.amount(), null, null,
                    snapshot.externalReference(), null, snapshot.localStatus(),
                    snapshot.mercadoPagoOrderId(), snapshot.createdAt(), true
            );
            MercadoPagoYapePaymentResponse reconciled = finishYapeOrder(prepared, yapeOrder);
            return statusResponse(
                    reconciled.orderId(), reconciled.status(), reconciled.approved(),
                    reconciled.amount(), reconciled.message()
            );
        }

        JsonNode remoteOrder;
        if (snapshot.mercadoPagoOrderId() == null || snapshot.mercadoPagoOrderId().isBlank()) {
            try {
                remoteOrder = mercadoPagoClient.findOrderByExternalReference(
                        snapshot.externalReference(), snapshot.createdAt()
                );
            } catch (RestClientException e) {
                log.warn("No se pudo buscar la orden anterior: local_order_id={}, error={}",
                        orderId, e.getClass().getSimpleName());
                return statusResponse(snapshot.orderId(), snapshot.localStatus(), false, snapshot.amount(),
                        "No se pudo consultar Mercado Pago. La orden sigue bloqueada para evitar duplicados.");
            }
            if (remoteOrder == null || remoteOrder.isNull() || remoteOrder.isMissingNode()) {
                if (markUnresolvedOrderFailed(orderId)) {
                    return statusResponse(snapshot.orderId(), "FAILED", false, snapshot.amount(),
                            "No se encontró la orden en Mercado Pago. El intento quedó cerrado y puedes volver a intentar.");
                }
                return statusResponse(snapshot.orderId(), snapshot.localStatus(), false, snapshot.amount(),
                        "La orden todavía se está creando. Espera unos minutos y vuelve a consultar.");
            }
            PreparedOrder prepared = new PreparedOrder(
                    snapshot.orderId(), null, null, snapshot.amount(), null, snapshot.localStatus(),
                    null, snapshot.externalReference(), null, "", "", false, null, snapshot.createdAt()
            );
            String recoveredId = validateAndAttachRemoteOrder(prepared, remoteOrder);
            snapshot = new OrderStatusSnapshot(
                    snapshot.orderId(), recoveredId, snapshot.externalReference(), snapshot.amount(),
                    snapshot.localStatus(), snapshot.paid(), snapshot.paymentMethod(), snapshot.createdAt()
            );
        } else {
            remoteOrder = mercadoPagoClient.getOrder(snapshot.mercadoPagoOrderId());
        }
        String remoteId = remoteOrder.path("id").asText("");
        String remoteReference = remoteOrder.path("external_reference").asText("");
        String remoteStatus = remoteOrder.path("status").asText("").toLowerCase();
        String remoteAmountText = remoteOrder.path("total_amount").asText("");

        if (!snapshot.mercadoPagoOrderId().equals(remoteId)
                || !snapshot.externalReference().equals(remoteReference)
                || remoteStatus.isBlank() || remoteAmountText.isBlank()) {
            throw new IllegalStateException(
                    "La información de la orden consultada no coincide con el cobro registrado."
            );
        }

        BigDecimal remoteAmount;
        try {
            remoteAmount = new BigDecimal(remoteAmountText).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Mercado Pago devolvió un importe inválido.", e);
        }
        BigDecimal expectedAmount = snapshot.amount().setScale(2, RoundingMode.HALF_UP);
        if (remoteAmount.compareTo(expectedAmount) != 0) {
            throw new IllegalStateException(
                    "El importe confirmado por Mercado Pago no coincide con el importe de la orden."
            );
        }
        // Orders API devuelve la moneda en `currency`; `currency_id` se conserva
        // como alternativa para respuestas antiguas/compatibles.
        String currency = remoteOrder.path("currency").asText(
                remoteOrder.path("currency_id").asText("")
        );
        if (!currency.isBlank() && !"PEN".equalsIgnoreCase(currency)) {
            throw new IllegalStateException("La orden de Mercado Pago no está expresada en soles.");
        }

        String remoteStatusDetail = remoteOrder.path("status_detail").asText("");
        BigDecimal remotePaidAmount = decimalOrNull(remoteOrder.path("total_paid_amount").asText(""));
        boolean accredited = "processed".equals(remoteStatus)
                && "accredited".equalsIgnoreCase(remoteStatusDetail)
                && equalsMoney(remotePaidAmount, expectedAmount);
        if (accredited) {
            String operationRef = remoteOrder.path("id").asText(snapshot.mercadoPagoOrderId());
            transactions.executeWithoutResult(status -> {
                MercadoPagoOrder order = orders.findByIdForUpdate(orderId)
                        .orElseThrow(() -> new IllegalArgumentException("Orden de Mercado Pago no encontrada."));
                if (order.loan == null || order.loan.agency == null) {
                    throw new AccessDeniedException("No puedes registrar pagos de otra sucursal.");
                }
                paymentService.processApprovedMercadoPagoOrder(
                        order, remotePaidAmount, operationRef, order.paymentMethod
                );
                order.status = "PAID";
                orders.save(order);
            });
            return statusResponse(orderId, "PAID", true, expectedAmount,
                    "Pago confirmado por Mercado Pago.");
        }

        String localStatus;
        String message;
        switch (remoteStatus) {
            case "created", "action_required" -> {
                localStatus = "PENDING";
                message = "El pago todavía está pendiente. Esperando confirmación de Mercado Pago.";
            }
            case "processing", "processed", "approved", "paid" -> {
                localStatus = "PROCESSING";
                message = "Mercado Pago aún no confirma la acreditación completa del pago.";
            }
            case "rejected", "failed" -> {
                localStatus = "FAILED";
                message = "Mercado Pago no aprobó el pago. Puedes generar una nueva orden.";
            }
            case "cancelled", "canceled" -> {
                localStatus = "CANCELED";
                message = "La orden de pago fue cancelada.";
            }
            case "expired" -> {
                localStatus = "EXPIRED";
                message = "El QR venció. Genera una nueva orden para volver a intentar el pago.";
            }
            default -> {
                localStatus = "PROCESSING";
                message = "Todavía no se recibió una confirmación definitiva de Mercado Pago.";
            }
        }

        final String statusToSave = localStatus;
        transactions.executeWithoutResult(status -> {
            MercadoPagoOrder order = orders.findByIdForUpdate(orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Orden de Mercado Pago no encontrada."));
            // Nunca degradar una orden que ya fue conciliada como pagada.
            if (order.payment == null && !"PAID".equalsIgnoreCase(order.status)) {
                order.status = statusToSave;
                orders.save(order);
            }
        });

        return statusResponse(orderId, localStatus, false, expectedAmount, message);
    }

    /**
     * Revisa y resuelve de forma segura la orden activa de una cuota.
     * Las órdenes Checkout Pro aún pagables se cancelan en Mercado Pago;
     * las órdenes sin ID remoto solo se liberan tras una búsqueda exacta
     * satisfactoria y un margen de creación vencido.
     */
    public MercadoPagoOrderStatusResponse reconcileActiveOrderForInstallment(
            Long installmentId,
            AppUser actor
    ) {
        if (!isAdvisor(actor) || !actor.enabled || actor.agency == null || !actor.agency.enabled) {
            throw new AccessDeniedException("Solo un asesor habilitado puede revisar órdenes de pago.");
        }

        ActiveOrderSnapshot active = transactions.execute(status -> {
            Installment installment = installments.findByIdForUpdate(installmentId)
                    .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada."));
            var existing = orders.findFirstByInstallment_IdAndStatusInOrderByCreatedAtDesc(
                    installment.id, ACTIVE_STATUSES
            );
            if (existing.isEmpty()) return null;
            MercadoPagoOrder order = existing.get();
            return new ActiveOrderSnapshot(preparedForCancellation(order), order.paymentMethod);
        });

        if (active == null) {
            return statusResponse(null, "NONE", false, null,
                    "Esta cuota no tiene órdenes de Mercado Pago pendientes.");
        }

        PreparedOrder prepared = active.prepared();
        if ("YAPE".equalsIgnoreCase(active.paymentMethod())) {
            return getOrderStatus(prepared.orderId(), actor);
        }

        if (prepared.mercadoPagoOrderId() == null || prepared.mercadoPagoOrderId().isBlank()) {
            final JsonNode remote;
            try {
                remote = mercadoPagoClient.findOrderByExternalReference(
                        prepared.externalReference(), prepared.createdAt()
                );
            } catch (RestClientException e) {
                log.warn("No se pudo reconciliar manualmente una orden sin ID remoto: local_order_id={}, error={}",
                        prepared.orderId(), e.getClass().getSimpleName());
                return statusResponse(prepared.orderId(), prepared.status(), false, prepared.amount(),
                        "No se pudo consultar Mercado Pago. La orden se mantiene bloqueada para evitar duplicados.");
            }

            if (remote == null || remote.isNull() || remote.isMissingNode()) {
                if (markUnresolvedOrderFailed(prepared.orderId())) {
                    return statusResponse(prepared.orderId(), "FAILED", false, prepared.amount(),
                            "Mercado Pago no encontró esta referencia después del tiempo de espera. El intento quedó cerrado y puedes volver a pagar.");
                }
                return statusResponse(prepared.orderId(), "CREATING", false, prepared.amount(),
                        "La orden todavía está dentro del tiempo de creación. Espera unos minutos y vuelve a revisar.");
            }

            String recoveredId = validateAndAttachRemoteOrder(prepared, remote);
            prepared = withRemoteOrderId(prepared, recoveredId);
        }

        try {
            cancelPreviousOrder(prepared);
        } catch (MercadoPagoOrderConflictException e) {
            return getOrderStatus(prepared.orderId(), actor);
        }
        return getOrderStatus(prepared.orderId(), actor);
    }

    private record ActiveOrderSnapshot(PreparedOrder prepared, String paymentMethod) {}

    private MercadoPagoOrderStatusResponse statusResponse(
            Long orderId, String status, boolean paid, BigDecimal amount, String message
    ) {
        return new MercadoPagoOrderStatusResponse(orderId, status, paid, amount, message);
    }

    private record OrderStatusSnapshot(
            Long orderId,
            String mercadoPagoOrderId,
            String externalReference,
            BigDecimal amount,
            String localStatus,
            boolean paid,
            String paymentMethod,
            Instant createdAt
    ) {}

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
    String mpStatus = remoteOrder.path("status").asText("").toLowerCase(Locale.ROOT);
    String statusDetail = remoteOrder.path("status_detail").asText("").toLowerCase(Locale.ROOT);
    String currency = remoteOrder.path("currency").asText(
            remoteOrder.path("currency_id").asText("")
    );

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

        boolean yapeOrder = "YAPE".equalsIgnoreCase(order.paymentMethod);
        boolean accredited = yapeOrder
                ? isYapeAccredited(remoteOrder, order.amount)
                : "processed".equals(mpStatus) && "accredited".equals(statusDetail);

        if (accredited) {
            BigDecimal paidAmount = decimalOrNull(
                    remoteOrder.path("total_paid_amount").asText("")
            );
            if (paidAmount == null || paidAmount.compareTo(order.amount) != 0) {
                throw new IllegalStateException("El importe acreditado no coincide.");
            }

            paymentService.processApprovedMercadoPagoOrder(
                    order,
                    paidAmount,
                    resourceId,
                    yapeOrder ? "YAPE" : "MERCADO_PAGO"
            );

        } else if ("failed".equals(mpStatus) || (yapeOrder && isYapeRejected(remoteOrder))) {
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

    private boolean isLoanPayable(String status) {
        if (status == null) return false;
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        return !List.of("JUDICIAL", "FINALIZADO", "PAGADO", "PAGADA", "CANCELADO", "CERRADO")
                .contains(normalized);
    }

    private boolean isAdvisor(AppUser actor) {
        if (actor == null || actor.role == null) return false;
        String role = actor.role.trim().toUpperCase(Locale.ROOT);
        if (role.startsWith("ROLE_")) role = role.substring(5);
        return "ADVISOR".equals(role);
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

    private record YapePreparation(
            PreparedYapeOrder yapeOrder,
            PreparedOrder previousOrderToCancel
    ) {}

    private record PreparedYapeOrder(
            Long orderId,
            Long loanId,
            Long installmentId,
            BigDecimal amount,
            String payerEmail,
            String phoneNumber,
            String externalReference,
            String idempotencyKey,
            String status,
            String mercadoPagoOrderId,
            Instant createdAt,
            boolean existing
    ) {}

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
            String mercadoPagoOrderId,
            Instant createdAt
    ) {}
}
