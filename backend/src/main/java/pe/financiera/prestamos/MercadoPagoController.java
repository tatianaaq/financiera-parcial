package pe.financiera.prestamos;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;

record MercadoPagoCheckoutRequest(
        @NotNull(message = "Selecciona una cuota.")
        Long installmentId,

        @NotNull(message = "Ingresa el importe que deseas cobrar.")
        @DecimalMin(value = "0.01", message = "El importe debe ser mayor que cero.")
        BigDecimal amount,

        @NotBlank(message = "Ingresa el correo del cliente para Mercado Pago.")
        @Email(message = "Ingresa un correo válido para el pagador.")
        String payerEmail
) {}

record ApiErrorResponse(String error) {}

record MercadoPagoYapeRequest(
        @NotNull(message = "Selecciona una cuota.")
        Long installmentId,

        @NotNull(message = "Indica si el pago es completo o parcial.")
        Boolean partial,

        @DecimalMin(value = "0.01", message = "El abono debe ser mayor que cero.")
        BigDecimal amount,

        @NotBlank(message = "Ingresa el correo del cliente.")
        @Email(message = "Ingresa un correo válido.")
        String payerEmail,

        @NotBlank(message = "Ingresa el celular asociado a Yape.")
        @Pattern(regexp = "\\d{9}", message = "El celular asociado a Yape debe tener exactamente 9 dígitos.")
        String phoneNumber,

        @NotBlank(message = "No se recibió el token seguro de Yape.")
        @Size(max = 2048, message = "El token de Yape no tiene un formato válido.")
        String yapeToken
) {}

@RestController
@RequestMapping("/api/mercadopago")
class MercadoPagoController {

    private final UserRepository users;
    private final MercadoPagoService mercadoPagoService;
    private final MercadoPagoClient mercadoPagoClient;

    MercadoPagoController(
            UserRepository users,
            MercadoPagoService mercadoPagoService,
            MercadoPagoClient mercadoPagoClient
    ) {
        this.users = users;
        this.mercadoPagoService = mercadoPagoService;
        this.mercadoPagoClient = mercadoPagoClient;
    }

    @PostMapping("/checkout")
    @PreAuthorize("isAuthenticated()")
    ResponseEntity<MercadoPagoCheckoutResponse> createCheckout(
            @Valid @RequestBody MercadoPagoCheckoutRequest request,
            Authentication authentication
    ) {
        if (authentication == null || authentication.getName() == null) {
            throw new AccessDeniedException("Usuario no autenticado.");
        }

        AppUser actor = users.findByUsername(authentication.getName())
                .orElseThrow(() -> new IllegalArgumentException("Usuario no encontrado."));

        MercadoPagoCheckoutResponse result = mercadoPagoService.createOrder(
                request.installmentId(), request.amount(), request.payerEmail(), actor
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    
    @PostMapping("/yape")
    @PreAuthorize("isAuthenticated()")
    ResponseEntity<MercadoPagoYapePaymentResponse> createYapePayment(
            @Valid @RequestBody MercadoPagoYapeRequest request,
            Authentication authentication
    ) {
        if (authentication == null || authentication.getName() == null) {
            throw new AccessDeniedException("Usuario no autenticado.");
        }

        AppUser actor = users.findByUsername(authentication.getName())
                .orElseThrow(() -> new IllegalArgumentException("Usuario no encontrado."));

        MercadoPagoYapePaymentResponse result = mercadoPagoService.createYapePayment(
                request.installmentId(),
                request.partial(),
                request.amount(),
                request.payerEmail(),
                request.phoneNumber(),
                request.yapeToken(),
                actor
        );
        return ResponseEntity.ok(result);
    }

    @PostMapping("/installments/{installmentId}/reconcile")
    @PreAuthorize("isAuthenticated()")
    ResponseEntity<MercadoPagoOrderStatusResponse> reconcileInstallmentOrder(
            @PathVariable Long installmentId,
            Authentication authentication
    ) {
        if (authentication == null || authentication.getName() == null) {
            throw new AccessDeniedException("Usuario no autenticado.");
        }

        AppUser actor = users.findByUsername(authentication.getName())
                .orElseThrow(() -> new IllegalArgumentException("Usuario no encontrado."));

        return ResponseEntity.ok(
                mercadoPagoService.reconcileActiveOrderForInstallment(installmentId, actor)
        );
    }

    @GetMapping("/orders/{orderId}/status")
    @PreAuthorize("isAuthenticated()")
    ResponseEntity<MercadoPagoOrderStatusResponse> getOrderStatus(
            @PathVariable Long orderId,
            Authentication authentication
    ) {
        if (authentication == null || authentication.getName() == null) {
            throw new AccessDeniedException("Usuario no autenticado.");
        }

        AppUser actor = users.findByUsername(authentication.getName())
                .orElseThrow(() -> new IllegalArgumentException("Usuario no encontrado."));

        return ResponseEntity.ok(mercadoPagoService.getOrderStatus(orderId, actor));
    }

@PostMapping("/webhook")
public ResponseEntity<Void> receiveWebhook(
        @RequestHeader(value = "x-signature", required = false)
        String xSignature,

        @RequestHeader(value = "x-request-id", required = false)
        String xRequestId,

        @RequestParam(value = "data.id", required = false)
        String queryDataId,

        @RequestBody JsonNode payload
) {
    // Validar el identificador recibido en la URL.
    if (queryDataId == null || queryDataId.isBlank()) {
        return ResponseEntity.badRequest().build();
    }

    // Verificar la autenticidad de la notificación.
    if (!mercadoPagoClient.isValidWebhookSignature(
            xSignature, xRequestId, queryDataId)) {
        return ResponseEntity.status(
                HttpStatus.UNAUTHORIZED
        ).build();
    }

    // Comprobar que ambos identificadores coincidan.
    String bodyDataId = payload.path("data").path("id").asText("");

    if (!queryDataId.equals(bodyDataId)) {
        return ResponseEntity.badRequest().build();
    }

    // Procesar la notificación verificada.
    mercadoPagoService.processWebhookEvent(payload);

    return ResponseEntity.ok().build();
}

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiErrorResponse> badRequest(IllegalArgumentException e) {
        String msg = e.getMessage() != null ? e.getMessage() : "Solicitud inválida.";
        return ResponseEntity.badRequest().body(new ApiErrorResponse(msg));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ApiErrorResponse> forbidden(AccessDeniedException e) {
        String msg = e.getMessage() != null ? e.getMessage() : "Acceso denegado.";
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new ApiErrorResponse(msg));
    }

    @ExceptionHandler(PaymentConflictException.class)
    ResponseEntity<ApiErrorResponse> paymentConflict(PaymentConflictException e) {
        String msg = e.getMessage() != null ? e.getMessage() : "La cuota no cumple el orden de pago.";
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiErrorResponse(msg));
    }

    @ExceptionHandler(MercadoPagoOrderConflictException.class)
    ResponseEntity<ApiErrorResponse> orderConflict(MercadoPagoOrderConflictException e) {
        String msg = e.getMessage() != null ? e.getMessage() : "Conflicto con una orden de Mercado Pago.";
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiErrorResponse(msg));
    }

    @ExceptionHandler(MercadoPagoPaymentRejectedException.class)
    ResponseEntity<ApiErrorResponse> yapeRejected(MercadoPagoPaymentRejectedException e) {
        String msg = e.getMessage() != null ? e.getMessage() : "Yape no aprobó el pago.";
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(new ApiErrorResponse(msg));
    }

    @ExceptionHandler(MercadoPagoCheckoutException.class)
    ResponseEntity<ApiErrorResponse> checkoutError(MercadoPagoCheckoutException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(new ApiErrorResponse(e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiErrorResponse> configurationError(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(new ApiErrorResponse(
                "No se pudo completar la operación de pago. Puedes volver a intentarlo; el sistema conservará la referencia para evitar órdenes duplicadas."
        ));
    }

    @ExceptionHandler(RestClientResponseException.class)
    ResponseEntity<ApiErrorResponse> mercadoPagoError(RestClientResponseException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(new ApiErrorResponse(
                "Mercado Pago no pudo completar la solicitud. Inténtalo nuevamente; no se generará una orden duplicada."
        ));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiErrorResponse> validationError(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst().map(error -> error.getDefaultMessage())
                .orElse("Revisa los datos enviados.");
        return ResponseEntity.badRequest().body(new ApiErrorResponse(message));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiErrorResponse> unreadableRequest() {
        return ResponseEntity.badRequest().body(new ApiErrorResponse(
                "Los datos enviados no tienen un formato válido."
        ));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ApiErrorResponse> integrityError() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiErrorResponse(
                "La cuota ya tiene una orden de pago activa o existe un dato incompatible."
        ));
    }
}
