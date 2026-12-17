package pe.financiera.prestamos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record MercadoPagoOrderResult(
        String id,
        String checkoutUrl
) {}

@Component
class MercadoPagoClient {

    private static final Set<String> REJECTED_ORDER_CODES = Set.of(
            "required_properties", "unsupported_properties", "invalid_properties",
            "property_value", "property_type", "invalid_total_amount",
            "order_items_total_amount_mismatch", "invalid_email_for_sandbox"
    );

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String accessToken;
    private final String apiBaseUrl;
    private final String webhookSecret;

    MercadoPagoClient(
            ObjectMapper objectMapper,
            @Value("${mercadopago.access-token:}") String accessToken,
            @Value("${mercadopago.api-base-url:https://api.mercadopago.com}") String apiBaseUrl,
            @Value("${mercadopago.webhook-secret:}") String webhookSecret
    ) {
        this.restTemplate = new RestTemplate();
        this.objectMapper = objectMapper;
        this.accessToken = accessToken;
        this.apiBaseUrl = apiBaseUrl;
        this.webhookSecret = webhookSecret;
    }

    static String newIdempotencyKey() {
        return UUID.randomUUID().toString();
    }

    static String cancellationIdempotencyKey(String externalReference) {
        String base = (externalReference != null && !externalReference.isBlank())
                ? externalReference
                : UUID.randomUUID().toString();
        return UUID.nameUUIDFromBytes(("cancel:" + base).getBytes(StandardCharsets.UTF_8)).toString();
    }

    boolean isValidWebhookSignature(String xSignature, String xRequestId, String dataId) {
        // Webhooks deben fallar cerrados: una configuración ausente nunca autentica la solicitud.
        if (webhookSecret == null || webhookSecret.isBlank()) {
            return false;
        }
        if (xSignature == null || xSignature.isBlank()) {
            return false;
        }

        String ts = null;
        String v1 = null;
        for (String part : xSignature.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2) {
                if ("ts".equals(kv[0].trim())) {
                    ts = kv[1].trim();
                } else if ("v1".equals(kv[0].trim())) {
                    v1 = kv[1].trim();
                }
            }
        }
        if (ts == null || v1 == null || v1.isBlank()) {
            return false;
        }

        StringBuilder manifest = new StringBuilder();
        if (dataId != null && !dataId.isBlank()) {
            manifest.append("id:").append(dataId.toLowerCase()).append(";");
        }
        if (xRequestId != null && !xRequestId.isBlank()) {
            manifest.append("request-id:").append(xRequestId).append(";");
        }
        manifest.append("ts:").append(ts).append(";");

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] rawHmac = mac.doFinal(manifest.toString().getBytes(StandardCharsets.UTF_8));
            String computedHex = HexFormat.of().formatHex(rawHmac);
            return MessageDigest.isEqual(
                    computedHex.toLowerCase().getBytes(StandardCharsets.UTF_8),
                    v1.toLowerCase().getBytes(StandardCharsets.UTF_8)
            );
        } catch (Exception e) {
            return false;
        }
    }

    MercadoPagoOrderResult createCheckoutOrder(
            String externalReference,
            BigDecimal amount,
            String title,
            String description,
            String payerEmail,
            String idempotencyKey
    ) {
        HttpHeaders headers = authHeaders();
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            headers.set("X-Idempotency-Key", idempotencyKey);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "online");
        body.put("processing_mode", "manual");
        body.put("config", Map.of(
    "payment_method", Map.of(
        "not_allowed_types", List.of("account_money")
    )
));
        body.put("capture_mode", "automatic_async");
        body.put("external_reference", externalReference);
        body.put("total_amount", amount.toPlainString());
        body.put("description", description);
        body.put("expiration_time", "PT15M");
        body.put("payer", Map.of("email", payerEmail));
        body.put("items", List.of(Map.of(
                "title", title,
                "description", description,
                "quantity", 1,
                "unit_price", amount.toPlainString()
        )));

        var entity = new HttpEntity<>(body, headers);
        String url = normalizedBaseUrl() + "/v1/orders";

        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);

        JsonNode json = parseJson(response.getBody());

        String id = json.path("id").asText("");
        // Este cliente utiliza Orders API (/v1/orders). Para este flujo se debe
        // utilizar exclusivamente checkout_url; init_point pertenece al flujo
        // anterior de preferencias y no debe usarse como fallback silencioso.
        String checkoutUrl = json.path("checkout_url").asText("");
        if (id.isBlank() || checkoutUrl.isBlank()) {
            throw new RestClientException(
                    "Mercado Pago no devolvió id y checkout_url para la orden de Checkout Pro."
            );
        }

        return new MercadoPagoOrderResult(id, checkoutUrl);
    }

    JsonNode getOrder(String orderId) {
        var entity = new HttpEntity<Void>(authHeaders());
        String url = normalizedBaseUrl() + "/v1/orders/" + orderId;
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
        return parseJson(response.getBody());
    }

    JsonNode cancelOrder(String orderId, String idempotencyKey) {
        HttpHeaders headers = authHeaders();
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            headers.set("X-Idempotency-Key", idempotencyKey);
        }
        var entity = new HttpEntity<Void>(headers);
        String url = normalizedBaseUrl() + "/v1/orders/" + orderId + "/cancel";
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
        return parseJson(response.getBody());
    }

    String checkoutErrorCode(RestClientResponseException exception) {
        try {
            JsonNode response = parseJson(exception.getResponseBodyAsString());
            String code = response.path("errors").path(0).path("code").asText();
            if (code.isBlank()) {
                code = response.path("code").asText(response.path("error").asText());
            }
            if (REJECTED_ORDER_CODES.contains(code) || "invalid_credentials".equals(code)) {
                return code;
            }
        } catch (RestClientException ignored) {
            // A proxy may return a non-JSON error response.
        }
        return "unknown";
    }

    void requireAccessToken() {
        if (accessToken == null || accessToken.isBlank()) {
            throw new MercadoPagoCheckoutException("El servicio de pagos aún no tiene configuradas las credenciales.");
        }
    }

    private HttpHeaders authHeaders() {
        requireAccessToken();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.setBearerAuth(accessToken.strip());
        return headers;
    }

    private String normalizedBaseUrl() {
        return (apiBaseUrl == null || apiBaseUrl.isBlank())
                ? "https://api.mercadopago.com"
                : apiBaseUrl.replaceAll("/+$", "");
    }

    private JsonNode parseJson(String raw) {
        try {
            return objectMapper.readTree(raw != null ? raw : "{}");
        } catch (Exception e) {
            throw new RestClientException("Failed to parse MercadoPago response JSON", e);
        }
    }
}
