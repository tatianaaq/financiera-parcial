package pe.financiera.prestamos;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

record MercadoPagoOrderResult(
        String id,
        String status,
        @JsonProperty("checkout_url") String checkoutUrl
) {}

@Component
class MercadoPagoClient {

    private static final Pattern REFERENCE_PATTERN =
            Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern ORDER_ID_PATTERN =
            Pattern.compile("[A-Za-z0-9_-]{1,100}");

    private final RestClient restClient;
    private final String accessToken;

    MercadoPagoClient(
            RestClient.Builder builder,
            @Value("${mercadopago.api-url:https://api.mercadopago.com}")
            String apiUrl,
            @Value("${mercadopago.access-token:}")
            String accessToken
    ) {
        this.restClient = builder
                .baseUrl(apiUrl)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .build();
        this.accessToken = accessToken == null ? "" : accessToken.trim();
    }

    MercadoPagoOrderResult createCheckoutOrder(
            String externalReference,
            BigDecimal amount,
            String itemTitle,
            String description,
            String idempotencyKey
    ) {
        requireAccessToken();

        if (externalReference == null ||
                !REFERENCE_PATTERN.matcher(externalReference).matches()) {
            throw new IllegalArgumentException("La referencia externa no es válida.");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("El importe debe ser mayor que cero.");
        }
        if (itemTitle == null || itemTitle.isBlank()) {
            throw new IllegalArgumentException("El concepto del pago es obligatorio.");
        }
        validateIdempotencyKey(idempotencyKey);

        String amountText = amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
        Map<String, Object> item = Map.of(
                "title", itemTitle,
                "quantity", 1,
                "unit_price", amountText
        );

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "online");
        body.put("processing_mode", "manual");
        body.put("capture_mode", "automatic_async");
        body.put("total_amount", amountText);
        body.put("external_reference", externalReference);
        body.put("description", description);
        body.put("items", List.of(item));

        JsonNode response = restClient.post()
                .uri("/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .header("X-Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);

        if (response == null || !response.hasNonNull("id") ||
                !response.hasNonNull("checkout_url")) {
            throw new IllegalStateException(
                    "Mercado Pago no devolvió el identificador y el enlace de la orden."
            );
        }

        String orderId = response.path("id").asText();
        String checkoutUrl = response.path("checkout_url").asText();
        if (orderId.isBlank() || checkoutUrl.isBlank()) {
            throw new IllegalStateException("Mercado Pago devolvió una orden sin enlace de pago.");
        }

        return new MercadoPagoOrderResult(
                orderId,
                response.path("status").asText("created"),
                checkoutUrl
        );
    }

    /** Consulta el estado real antes de decidir si una orden anterior puede cancelarse. */
    JsonNode getOrder(String orderId) {
        requireAccessToken();
        validateOrderId(orderId);

        JsonNode response = restClient.get()
                .uri("/v1/orders/{orderId}", orderId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .retrieve()
                .body(JsonNode.class);

        if (response == null || !response.hasNonNull("status")) {
            throw new IllegalStateException("Mercado Pago no devolvió el estado de la orden anterior.");
        }
        return response;
    }

    /** Cancela únicamente después de que el servicio haya verificado el estado remoto. */
    JsonNode cancelOrder(String orderId, String idempotencyKey) {
        requireAccessToken();
        validateOrderId(orderId);
        validateIdempotencyKey(idempotencyKey);

        JsonNode response = restClient.post()
                .uri("/v1/orders/{orderId}/cancel", orderId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .header("X-Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(JsonNode.class);

        if (response == null || !response.hasNonNull("status")) {
            throw new IllegalStateException("Mercado Pago no confirmó la cancelación de la orden.");
        }
        return response;
    }

    /** La misma orden conserva la misma clave de cancelación si se reintenta tras un fallo. */
    static String cancellationIdempotencyKey(String externalReference) {
        return UUID.nameUUIDFromBytes(
                ("mercadopago-cancel:" + externalReference).getBytes(StandardCharsets.UTF_8)
        ).toString();
    }

    static String newIdempotencyKey() {
        return UUID.randomUUID().toString();
    }

    private void requireAccessToken() {
        if (accessToken.isBlank()) {
            throw new IllegalStateException("No se configuró el Access Token de Mercado Pago.");
        }
    }

    private void validateOrderId(String orderId) {
        if (orderId == null || !ORDER_ID_PATTERN.matcher(orderId).matches()) {
            throw new IllegalArgumentException("El identificador de la orden de Mercado Pago no es válido.");
        }
    }

    private void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("La clave de idempotencia no es válida.");
        }
    }
}
