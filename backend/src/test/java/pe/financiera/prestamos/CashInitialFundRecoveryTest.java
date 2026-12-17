package pe.financiera.prestamos;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:cash_initial_fund_recovery;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "app.seed.enabled=true",
        "app.seed-password=AcademicTest123!",
        "app.admin.password=AcademicTest123!",
        "mercadopago.access-token=",
        "supabase.service-role-key=",
        "dni.api.key="
})
class CashInitialFundRecoveryTest {
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @LocalServerPort int port;

    @Test
    void recoversUninitializedZeroButPreservesARealZeroBalance() {
        AppUser advisorUser = users.findByUsername("asesor.trujillo").orElseThrow();
        TestRestTemplate advisor = rest.withBasicAuth("asesor.trujillo", "AcademicTest123!");
        String api = "http://localhost:" + port + "/api";

        // Simula una sesión antigua cerrada en cero, sin ningún movimiento financiero.
        jdbc.update("""
            INSERT INTO cash_sessions(
                agency_id, opened_by_id, opened_at, opening_amount, status,
                closed_by_id, closed_at, expected_amount, counted_amount, difference_amount
            ) VALUES (?, ?, now(), 0, 'CLOSED', ?, now(), 0, 0, 0)
            """, advisorUser.agency.id, advisorUser.id, advisorUser.id);

        Map<?, ?> recovered = body(advisor.postForEntity(api + "/cash/open", null, Map.class));
        assertMoney("50000.00", recovered.get("openingAmount"));
        Long sessionId = ((Number) recovered.get("sessionId")).longValue();

        // Cierra la sesión y simula que los S/ 50,000 se utilizaron realmente.
        body(advisor.postForEntity(api + "/cash/close", null, Map.class));
        jdbc.update("""
            UPDATE cash_sessions
            SET expected_amount=0, counted_amount=0, difference_amount=0
            WHERE id=?
            """, sessionId);
        jdbc.update("""
            INSERT INTO cash_movements(
                session_id, recorded_by_id, created_at, movement_type,
                amount, description, request_key
            ) VALUES (?, ?, now(), 'EXPENSE', 50000, 'Prueba: capital totalmente utilizado', ?)
            """, sessionId, advisorUser.id, "cash-test-depletion-" + sessionId);

        Map<?, ?> depleted = body(advisor.postForEntity(api + "/cash/open", null, Map.class));
        assertMoney("0.00", depleted.get("openingAmount"));
        assertMoney("0.00", depleted.get("balance"));
    }

    private static Map<?, ?> body(ResponseEntity<Map> response) {
        assertTrue(response.getStatusCode().is2xxSuccessful(), response::toString);
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private static void assertMoney(String expected, Object actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual.toString())),
                () -> "Esperado " + expected + ", obtenido " + actual);
    }
}
