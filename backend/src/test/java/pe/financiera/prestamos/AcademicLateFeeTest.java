package pe.financiera.prestamos;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:academic_late_fee;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "LOAN_DEMO_LATE_FEE_ENABLED=true",
        "app.seed.enabled=true",
        "app.seed-password=AcademicTest123!",
        "app.admin.password=AcademicTest123!",
        "mercadopago.access-token=",
        "supabase.service-role-key=",
        "dni.api.key="
})
class AcademicLateFeeTest {
    @Autowired TestRestTemplate rest;
    @Autowired ClientRepository clients;
    @Autowired AgencyRepository agencies;
    @Autowired InstallmentRepository installments;
    @LocalServerPort int port;

    @Test
    void paymentApiPausesLateFeeAndCashCarriesOver() {
        TestRestTemplate advisor = rest.withBasicAuth("asesor.trujillo", "AcademicTest123!");
        String api = "http://localhost:" + port + "/api";
        assertMoney("50000.00", body(advisor.postForEntity(api + "/cash/open", null, Map.class)).get("openingAmount"));

        Client client = new Client();
        client.dni = "87990022";
        client.names = "CLIENTE";
        client.surnames = "PRUEBA";
        client.agency = agencies.findByName("Trujillo").orElseThrow();
        Long clientId = clients.saveAndFlush(client).id;
        LocalDate today = LoanCalendar.todayInLima();
        Map<?, ?> loan = body(advisor.postForEntity(api + "/loans", Map.of(
                "clientId", clientId, "amount", "2000", "installments", "1",
                "customerAccepted", true, "quoteDate", today.toString()), Map.class));
        assertMoney("48000.00", body(advisor.getForEntity(api + "/cash", Map.class)).get("balance"));
        body(advisor.postForEntity(api + "/cash/close", null, Map.class));
        assertMoney("48000.00", body(advisor.postForEntity(api + "/cash/open", null, Map.class)).get("openingAmount"));

        Installment row = installments.findByLoanIdOrderByNumber(((Number) loan.get("id")).longValue()).getFirst();
        assertTrue(row.lateFeeEnabled);
        row.dueDate = today.minusDays(2);
        installments.saveAndFlush(row);
        BigDecimal accrued = InstallmentLateFee.pending(row, today);
        BigDecimal remaining = row.scheduledOutstanding().subtract(new BigDecimal("100.00"));
        body(advisor.postForEntity(api + "/payments", Map.of(
                "installmentId", row.id, "amount", "100.00", "reference", "ACADEMIC-LATE-FEE"), Map.class));
        assertMoney("48100.00", body(advisor.getForEntity(api + "/cash", Map.class)).get("balance"));

        Installment updated = installments.findById(row.id).orElseThrow();
        LocalDate nextMonth = today.withDayOfMonth(1).plusMonths(1);
        assertEquals(nextMonth, updated.lateFeeResumeOn);
        assertMoney(accrued.toPlainString(), InstallmentLateFee.pending(updated, nextMonth.minusDays(1)));
        BigDecimal resumed = accrued.add(remaining.multiply(new BigDecimal("0.01")))
                .setScale(2, java.math.RoundingMode.HALF_UP);
        assertMoney(resumed.toPlainString(), InstallmentLateFee.pending(updated, nextMonth));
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

    @Test
    void partialPaymentFreezesFeeAndRestartsAtNextMonthOnReducedBalance() {
        Installment row = new Installment();
        row.lateFeeEnabled = true;
        row.dueDate = LocalDate.of(2026, 12, 14);
        row.principalDue = new BigDecimal("100.00");
        LocalDate paymentDate = LocalDate.of(2026, 12, 16);

        assertEquals(new BigDecimal("2.00"), InstallmentLateFee.pending(row, paymentDate));
        InstallmentLateFee.applyPayment(row, paymentDate, BigDecimal.ZERO);
        row.principalPaid = new BigDecimal("40.00");

        assertEquals(LocalDate.of(2027, 1, 1), row.lateFeeResumeOn);
        assertEquals(new BigDecimal("62.00"), row.outstandingOn(LocalDate.of(2026, 12, 31)));
        assertEquals(new BigDecimal("62.60"), row.outstandingOn(LocalDate.of(2027, 1, 1)));
        assertEquals(new BigDecimal("63.20"), row.outstandingOn(LocalDate.of(2027, 1, 2)));
    }
}
