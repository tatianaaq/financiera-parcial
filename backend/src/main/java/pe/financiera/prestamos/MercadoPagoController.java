package pe.financiera.prestamos;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.http.converter.HttpMessageNotReadableException;

import java.math.BigDecimal;
import java.util.Map;

record MercadoPagoCheckoutRequest(
        @NotNull(message = "Selecciona una cuota.")
        Long installmentId,

        @NotNull(message = "Ingresa el importe que deseas cobrar.")
        @DecimalMin(value = "0.01", message = "El importe debe ser mayor que cero.")
        BigDecimal amount
) {}

@RestController
@RequestMapping("/api/mercadopago")
class MercadoPagoController {

    private final UserRepository users;
    private final MercadoPagoService mercadoPagoService;

    MercadoPagoController(UserRepository users, MercadoPagoService mercadoPagoService) {
        this.users = users;
        this.mercadoPagoService = mercadoPagoService;
    }

    @PostMapping("/checkout")
    @PreAuthorize("hasRole('ADVISOR')")
    ResponseEntity<MercadoPagoCheckoutResponse> createCheckout(
            @Valid @RequestBody MercadoPagoCheckoutRequest request,
            Authentication authentication
    ) {
        AppUser actor = users.findByUsername(authentication.getName())
                .orElseThrow(() -> new IllegalArgumentException("Usuario no encontrado."));

        MercadoPagoCheckoutResponse result = mercadoPagoService.createOrder(
                request.installmentId(), request.amount(), actor
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Map<String, String>> forbidden(AccessDeniedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(MercadoPagoOrderConflictException.class)
    ResponseEntity<Map<String, String>> orderConflict(MercadoPagoOrderConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<Map<String, String>> configurationError(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of(
                        "error",
                        "No se pudo completar la operación de pago. Puedes volver a intentarlo; el sistema conservará la referencia para evitar órdenes duplicadas."
                ));
    }

    @ExceptionHandler(RestClientResponseException.class)
    ResponseEntity<Map<String, String>> mercadoPagoError(RestClientResponseException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of(
                        "error",
                        "Mercado Pago no pudo completar la solicitud. Inténtalo nuevamente; no se generará una orden duplicada."
                ));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, String>> validationError(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst().map(error -> error.getDefaultMessage())
                .orElse("Revisa los datos enviados.");
        return ResponseEntity.badRequest().body(Map.of("error", message));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> unreadableRequest() {
        return ResponseEntity.badRequest().body(Map.of(
                "error", "Los datos enviados no tienen un formato válido."
        ));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<Map<String, String>> integrityError() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "error", "La cuota ya tiene una orden de pago activa o existe un dato incompatible."
        ));
    }
}
