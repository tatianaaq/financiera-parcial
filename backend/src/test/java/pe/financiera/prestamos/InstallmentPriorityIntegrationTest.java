package pe.financiera.prestamos;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:installment_priority;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "app.seed.enabled=true",
        "app.seed-password=PriorityTest123!",
        "app.admin.password=PriorityTest123!",
        "dni.api.key="
})
class InstallmentPriorityIntegrationTest {
    @Autowired TestRestTemplate rest;
    @Autowired AgencyRepository agencies;
    @Autowired ClientRepository clients;
    @Autowired LoanRepository loans;
    @LocalServerPort int port;

    @Test
    void laterInstallmentIsBlockedUntilPreviousInstallmentIsFullyPaid() {
        TestRestTemplate advisor = rest.withBasicAuth("asesor.trujillo", "PriorityTest123!");
        String api = "http://localhost:" + port + "/api";
        Map cashState = advisor.getForObject(api + "/cash", Map.class);
        if (!Boolean.TRUE.equals(cashState.get("open"))) {
            ResponseEntity<Map> opened = advisor.postForEntity(api + "/cash/open", Map.of(), Map.class);
            assertTrue(opened.getStatusCode().is2xxSuccessful(), opened.toString());
        }

        Client client = new Client();
        client.dni = "87990024";
        client.names = "PRUEBA";
        client.surnames = "PRIORIDAD";
        client.agency = agencies.findByName("Trujillo").orElseThrow();
        Long clientId = clients.saveAndFlush(client).id;

        LocalDate today = LoanCalendar.todayInLima();
        ResponseEntity<Map> created = advisor.postForEntity(api + "/loans", Map.of(
                "clientId", clientId, "amount", "600", "installments", "3",
                "customerAccepted", true, "quoteDate", today.toString()), Map.class);
        assertEquals(200, created.getStatusCode().value(), created.toString());
        Long loanId = ((Number) created.getBody().get("id")).longValue();

        List schedule = advisor.getForObject(api + "/loans/" + loanId + "/schedule", List.class);
        Map first = (Map) schedule.get(0);
        Map second = (Map) schedule.get(1);
        Long firstId = ((Number) first.get("id")).longValue();
        Long secondId = ((Number) second.get("id")).longValue();

        ResponseEntity<Map> blocked = advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", secondId, "amount", "1.00", "reference", "PRIORITY-BLOCK-1"), Map.class);
        assertEquals(409, blocked.getStatusCode().value(), blocked.toString());
        assertTrue(String.valueOf(blocked.getBody().get("error")).contains("cuota 1"));

        ResponseEntity<Map> partialFirst = advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", firstId, "amount", "1.00", "reference", "PRIORITY-FIRST-PARTIAL"), Map.class);
        assertEquals(201, partialFirst.getStatusCode().value(), partialFirst.toString());

        List refreshed = advisor.getForObject(api + "/loans/" + loanId + "/schedule", List.class);
        Map refreshedFirst = (Map) refreshed.get(0);
        BigDecimal remainingFirst = new BigDecimal(refreshedFirst.get("outstanding").toString());
        ResponseEntity<Map> blockedAfterPartial = advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", secondId, "amount", "1.00", "reference", "PRIORITY-BLOCK-2"), Map.class);
        assertEquals(409, blockedAfterPartial.getStatusCode().value(), blockedAfterPartial.toString());

        ResponseEntity<Map> completeFirst = advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", firstId, "amount", remainingFirst.toPlainString(), "reference", "PRIORITY-FIRST-FINAL"), Map.class);
        assertEquals(201, completeFirst.getStatusCode().value(), completeFirst.toString());

        ResponseEntity<Map> secondAfterFirstPaid = advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", secondId, "amount", "1.00", "reference", "PRIORITY-SECOND-OK"), Map.class);
        assertEquals(201, secondAfterFirstPaid.getStatusCode().value(), secondAfterFirstPaid.toString());

        List<Map> afterSecondPartial = advisor.getForObject(api + "/loans/" + loanId + "/schedule", List.class);
        Map secondRow = afterSecondPartial.get(1);
        BigDecimal secondRemaining = new BigDecimal(secondRow.get("outstanding").toString());
        ResponseEntity<Map> finishSecond = advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", secondId, "amount", secondRemaining.toPlainString(), "reference", "PRIORITY-SECOND-FINAL"), Map.class);
        assertEquals(201, finishSecond.getStatusCode().value(), finishSecond.toString());

        List<Map> beforeThirdPayment = advisor.getForObject(api + "/loans/" + loanId + "/schedule", List.class);
        Map thirdRow = beforeThirdPayment.get(2);
        Long thirdId = ((Number) thirdRow.get("id")).longValue();
        BigDecimal thirdRemaining = new BigDecimal(thirdRow.get("outstanding").toString());
        ResponseEntity<Map> finishThird = advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", thirdId, "amount", thirdRemaining.toPlainString(), "reference", "PRIORITY-THIRD-FINAL"), Map.class);
        assertEquals(201, finishThird.getStatusCode().value(), finishThird.toString());
        assertEquals("PAGADO", loans.findById(loanId).orElseThrow().status,
                "El préstamo debe marcarse PAGADO al cancelar todas las cuotas.");
    }
}
