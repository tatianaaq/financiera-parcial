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
    private static String previousCompoundSetting;

    @org.junit.jupiter.api.BeforeAll
    static void enableAcademicCompounding() {
        previousCompoundSetting = System.getProperty("ACADEMIC_COMPOUND_LATE_FEE");
        System.setProperty("ACADEMIC_COMPOUND_LATE_FEE", "true");
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreAcademicCompounding() {
        if (previousCompoundSetting == null) System.clearProperty("ACADEMIC_COMPOUND_LATE_FEE");
        else System.setProperty("ACADEMIC_COMPOUND_LATE_FEE", previousCompoundSetting);
    }
    @Autowired TestRestTemplate rest;
    @Autowired ClientRepository clients;
    @Autowired AgencyRepository agencies;
    @Autowired InstallmentRepository installments;
    @LocalServerPort int port;

    @Test
    void dailyLateFeeCompoundsOnOutstandingDebt() {
        Installment first = new Installment();
        first.lateFeeEnabled = true;
        first.dueDate = LocalDate.of(2025, 12, 20);
        first.principalDue = new BigDecimal("1.89");
        first.interestDue = new BigDecimal("0.27");

        // Mora compuesta diaria, redondeada a céntimos cada día.
        assertMoney("77.05", InstallmentLateFee.pending(first, LocalDate.of(2026, 12, 17)));

        Installment example = new Installment();
        example.lateFeeEnabled = true;
        example.dueDate = LocalDate.of(2026, 12, 17);
        example.principalDue = new BigDecimal("100.00");
        assertMoney("0.00", InstallmentLateFee.pending(example, LocalDate.of(2026, 12, 17)));
        assertMoney("1.00", InstallmentLateFee.pending(example, LocalDate.of(2026, 12, 18)));
        assertMoney("2.01", InstallmentLateFee.pending(example, LocalDate.of(2026, 12, 19)));
        assertMoney("3.03", InstallmentLateFee.pending(example, LocalDate.of(2026, 12, 20)));

        Installment last = new Installment();
        last.lateFeeEnabled = true;
        last.dueDate = LocalDate.of(2026, 5, 19);
        last.principalDue = new BigDecimal("2.10");
        last.interestDue = new BigDecimal("0.05");

        assertMoney("15.57", InstallmentLateFee.pending(last, LocalDate.of(2026, 12, 17)));
    }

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
        BigDecimal resumed = accrued.add(remaining.add(accrued).multiply(new BigDecimal("0.01")))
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

        assertMoney("2.01", InstallmentLateFee.pending(row, paymentDate));
        InstallmentLateFee.applyPayment(row, paymentDate, BigDecimal.ZERO, true);
        row.principalPaid = new BigDecimal("40.00");

        assertEquals(LocalDate.of(2027, 1, 1), row.lateFeeResumeOn);
        assertMoney("62.01", row.outstandingOn(LocalDate.of(2026, 12, 31)));
        assertMoney("62.63", row.outstandingOn(LocalDate.of(2027, 1, 1)));
        assertMoney("63.26", row.outstandingOn(LocalDate.of(2027, 1, 2)));
    }


    @Test
    void decemberPartialPaymentFreezesTenSolesAndResumesOnReducedBalanceInJanuary() {
        Installment row = new Installment();
        row.lateFeeEnabled = true;
        row.dueDate = LocalDate.of(2026, 12, 6);
        row.principalDue = new BigDecimal("100.00");
        LocalDate paymentDate = LocalDate.of(2026, 12, 16);

        assertMoney("10.46", InstallmentLateFee.pending(row, paymentDate));

        // El pago parcial se asigna primero al capital; el remanente disponible
        // para mora es cero, pero el saldo de mora calculado queda congelado.
        InstallmentLateFee.applyPayment(row, paymentDate, BigDecimal.ZERO, true);
        row.principalPaid = new BigDecimal("40.00");

        assertEquals(LocalDate.of(2027, 1, 1), row.lateFeeResumeOn);
        assertMoney("10.46", InstallmentLateFee.pending(row, LocalDate.of(2026, 12, 31)));
        assertMoney("11.16", InstallmentLateFee.pending(row, LocalDate.of(2027, 1, 1)));
        assertMoney("11.88", InstallmentLateFee.pending(row, LocalDate.of(2027, 1, 2)));
    }


    @Test
    void payingOnlyAccruedLateFeeDoesNotPauseDailyAccrualOnUnchangedInstallmentBalance() {
        Installment row = new Installment();
        row.lateFeeEnabled = true;
        row.dueDate = LocalDate.of(2026, 12, 6);
        row.principalDue = new BigDecimal("100.00");
        LocalDate paymentDate = LocalDate.of(2026, 12, 16);

        assertMoney("10.46", InstallmentLateFee.pending(row, paymentDate));
        InstallmentLateFee.applyPayment(row, paymentDate, new BigDecimal("5.00"), false);

        assertEquals(paymentDate.plusDays(1), row.lateFeeResumeOn);
        assertMoney("5.46", InstallmentLateFee.pending(row, LocalDate.of(2026, 12, 16)));
        assertMoney("6.51", InstallmentLateFee.pending(row, LocalDate.of(2026, 12, 17)));
    }


    @Test
    void payingLateFeeAfterAnAmortizationDoesNotCancelTheMonthlyPause() {
        Installment row = new Installment();
        row.lateFeeEnabled = true;
        row.dueDate = LocalDate.of(2026, 12, 6);
        row.principalDue = new BigDecimal("100.00");
        LocalDate amortizationDate = LocalDate.of(2026, 12, 16);

        InstallmentLateFee.applyPayment(row, amortizationDate, BigDecimal.ZERO, true);
        row.principalPaid = new BigDecimal("40.00");

        InstallmentLateFee.applyPayment(
                row, LocalDate.of(2026, 12, 20), new BigDecimal("1.00"), false);

        assertEquals(LocalDate.of(2027, 1, 1), row.lateFeeResumeOn);
        assertMoney("9.46", InstallmentLateFee.pending(row, LocalDate.of(2026, 12, 31)));
        assertMoney("10.15", InstallmentLateFee.pending(row, LocalDate.of(2027, 1, 1)));
    }

}
