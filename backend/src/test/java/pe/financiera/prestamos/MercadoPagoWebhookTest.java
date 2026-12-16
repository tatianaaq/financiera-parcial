
package pe.financiera.prestamos;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MercadoPagoWebhookTest {

    private static final String SECRET = "secreto-local-pruebas";
    private static final String ORDER_ID = "123456789";
    private static final String REQUEST_ID = "request-test-001";
    private static final String TS = "1760000000";

    private MercadoPagoController controller;
    private MercadoPagoService service;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();

        service = mock(MercadoPagoService.class);

        MercadoPagoClient client = new MercadoPagoClient(
                mapper,
                "token-de-prueba",
                "https://api.mercadopago.com",
                SECRET
        );

        controller = new MercadoPagoController(
                mock(UserRepository.class),
                service,
                client
        );
    }

    private String validSignature() throws Exception {
        String manifest = "id:" + ORDER_ID
                + ";request-id:" + REQUEST_ID
                + ";ts:" + TS + ";";

        Mac mac = Mac.getInstance("HmacSHA256");

        mac.init(new SecretKeySpec(
                SECRET.getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"
        ));

        String hash = HexFormat.of().formatHex(
                mac.doFinal(
                        manifest.getBytes(StandardCharsets.UTF_8)
                )
        );

        return "ts=" + TS + ",v1=" + hash;
    }

    private JsonNode payload(String id) throws Exception {
        return mapper.readTree(
                "{\"type\":\"order\",\"data\":{\"id\":\""
                        + id + "\"}}"
        );
    }

    @Test
    void acceptsValidSignature() throws Exception {
        JsonNode body = payload(ORDER_ID);

        var response = controller.receiveWebhook(
                validSignature(),
                REQUEST_ID,
                ORDER_ID,
                body
        );

        assertEquals(HttpStatus.OK, response.getStatusCode());

        verify(service).processWebhookEvent(body);
    }

    @Test
    void rejectsInvalidSignature() throws Exception {
        var response = controller.receiveWebhook(
                "ts=" + TS + ",v1=firma-invalida",
                REQUEST_ID,
                ORDER_ID,
                payload(ORDER_ID)
        );

        assertEquals(
                HttpStatus.UNAUTHORIZED,
                response.getStatusCode()
        );

        verifyNoInteractions(service);
    }

    @Test
    void rejectsDifferentOrderIds() throws Exception {
        var response = controller.receiveWebhook(
                validSignature(),
                REQUEST_ID,
                ORDER_ID,
                payload("999999999")
        );

        assertEquals(
                HttpStatus.BAD_REQUEST,
                response.getStatusCode()
        );

        verifyNoInteractions(service);
    }

    @Test
    void rejectsMissingOrderId() throws Exception {
        var response = controller.receiveWebhook(
                validSignature(),
                REQUEST_ID,
                null,
                payload(ORDER_ID)
        );

        assertEquals(
                HttpStatus.BAD_REQUEST,
                response.getStatusCode()
        );

        verifyNoInteractions(service);
    }
}
