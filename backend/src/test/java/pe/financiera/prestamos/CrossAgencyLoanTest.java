package pe.financiera.prestamos;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.List;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
    "spring.datasource.url=jdbc:h2:mem:cross_branch;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.flyway.enabled=false",
    "app.seed.enabled=true", "app.seed-password=TestPass123!", "app.admin.password=TestPass123!", "dni.api.key="
})
class CrossAgencyLoanTest {
    @Autowired AgencyRepository agencies;
    @Autowired ClientRepository clients;
    @Autowired LoanRepository loans;
    @Autowired InstallmentRepository installments;
    @Autowired TestRestTemplate rest;
    @LocalServerPort int port;
    private static final AtomicInteger NEXT = new AtomicInteger(1);
    Long clientId;

    @BeforeEach void setUp() {
        openCash("piura");
        openCash("chimbote");
        Client c = new Client();
        c.dni=String.format("87%06d",NEXT.getAndIncrement());
        c.names="CLIENTE"; c.surnames="DE PRUEBA";
        c.agency=agencies.findByName("Piura").orElseThrow();
        clientId=clients.saveAndFlush(c).id;
    }

    private void openCash(String agency) {
        TestRestTemplate advisor=rest.withBasicAuth("asesor."+agency,"TestPass123!");
        Map state=advisor.getForObject("http://localhost:"+port+"/api/cash",Map.class);
        if(Boolean.TRUE.equals(state.get("open"))) return;
        ResponseEntity<Map> response=advisor
                .postForEntity("http://localhost:"+port+"/api/cash/open",Map.of(),Map.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(),response.toString());
    }

    ResponseEntity<Map> send(String agency, String url, String amount) {
        return rest.withBasicAuth("asesor."+agency, "TestPass123!")
                .postForEntity("http://localhost:"+port+url,
                    Map.of("clientId",clientId,"amount",amount,"installments","6","customerAccepted",true,"quoteDate",LoanCalendar.todayInLima().toString()),Map.class);
    }

    @Test void crossOfficeLoanCanBeEvaluatedWithinRemainingNationalLimit() {
        assertEquals(200,send("piura", "/api/loans", "6000").getStatusCode().value());
        ResponseEntity<Map> evaluation=send("chimbote", "/api/loans/evaluation", "4000");
        assertEquals(200,evaluation.getStatusCode().value(),evaluation.toString());
        assertEquals("Chimbote",evaluation.getBody().get("agency"));
        assertEquals(0, new java.math.BigDecimal(evaluation.getBody().get("availableOriginalCapital").toString()).compareTo(new java.math.BigDecimal("4000.00")));
    }

    @Test void secondOfficeCanGrantButCannotExceedNationalOriginalCapitalLimit() {
        assertEquals(200,send("piura", "/api/loans", "6000").getStatusCode().value());
        ResponseEntity<Map> second=send("chimbote", "/api/loans", "4000");
        assertEquals(200,second.getStatusCode().value(),second.toString());
        assertEquals("Chimbote",second.getBody().get("agency"));
        ResponseEntity<Map> third=send("chimbote", "/api/loans", "1");
        assertTrue(third.getStatusCode().is4xxClientError(),"No debe superar el límite nacional de 10,000");
    }
    @Test void advisorSeesOtherAgencyLoansOnlyAfterExplicitSearch() {
        ResponseEntity<Map> created = send("piura", "/api/loans", "6000");
        assertEquals(200, created.getStatusCode().value(), created.toString());
        Long piuraLoanId = ((Number) created.getBody().get("id")).longValue();

        TestRestTemplate chimbote = rest.withBasicAuth("asesor.chimbote", "TestPass123!");
        ResponseEntity<List> defaultPortfolio = chimbote.getForEntity(
                "http://localhost:" + port + "/api/loans", List.class);
        assertEquals(200, defaultPortfolio.getStatusCode().value());
        assertFalse(loanIds(defaultPortfolio.getBody()).contains(piuraLoanId),
                "Sin búsqueda, el asesor no debe ver préstamos de otra sede.");

        ResponseEntity<List> searched = chimbote.getForEntity(
                "http://localhost:" + port + "/api/loans?document=" + clients.findById(clientId).orElseThrow().dni,
                List.class);
        assertEquals(200, searched.getStatusCode().value());
        assertNotNull(searched.getBody());
        assertEquals(1, searched.getBody().size(),
                "La búsqueda explícita debe encontrar el préstamo de otra sede.");
        Map<?, ?> found = (Map<?, ?>) searched.getBody().getFirst();
        assertEquals("Piura", found.get("agency"));
    }



    @Test void advisorDefaultPortfolioShowsCurrentMonthAndOverdueLoansOnlyInOwnAgency() {
        LocalDate today = LoanCalendar.todayInLima();
        LocalDate currentMonthDue = today.getDayOfMonth() < today.lengthOfMonth()
                ? today.plusDays(1) : today;

        Long currentMonthLoanId = createLoan("piura");
        Long activeLoanWithNextInstallmentNextMonthId = createLoan("piura");
        Long overdueLoanId = createLoan("piura");
        Long paidLoanId = createLoan("piura");
        Long fullyPaidButStillActiveId = createLoan("piura");
        Long judicialLoanId = createLoan("piura");
        Long otherAgencyLoanId = createLoan("chimbote");

        setFirstDueDate(currentMonthLoanId, currentMonthDue);
        setFirstDueDate(activeLoanWithNextInstallmentNextMonthId, today.plusMonths(1));
        setFirstDueDate(overdueLoanId, today.minusDays(20));
        setFirstDueDate(paidLoanId, today.minusDays(10));
        markInstallmentsPaid(fullyPaidButStillActiveId);
        setFirstDueDate(judicialLoanId, today.minusDays(10));
        setFirstDueDate(otherAgencyLoanId, currentMonthDue);

        Loan paid = loans.findById(paidLoanId).orElseThrow();
        paid.status = "PAGADO";
        loans.saveAndFlush(paid);
        Loan judicial = loans.findById(judicialLoanId).orElseThrow();
        judicial.status = "JUDICIAL";
        loans.saveAndFlush(judicial);

        TestRestTemplate piura = rest.withBasicAuth("asesor.piura", "TestPass123!");
        ResponseEntity<List> piuraDefault = piura.getForEntity(
                "http://localhost:" + port + "/api/loans", List.class);
        assertEquals(200, piuraDefault.getStatusCode().value());
        List<Long> piuraIds = loanIds(piuraDefault.getBody());

        assertTrue(piuraIds.contains(currentMonthLoanId),
                "Debe aparecer el préstamo con cuota pendiente en el mes actual.");
        assertFalse(piuraIds.contains(activeLoanWithNextInstallmentNextMonthId),
                "Un préstamo cuya siguiente cuota vence el próximo mes no debe aparecer en la cartera inicial.");
        assertTrue(piuraIds.contains(overdueLoanId),
                "Debe aparecer el préstamo moroso aunque su cuota venciera en un mes anterior.");
        assertFalse(piuraIds.contains(paidLoanId), "Los préstamos pagados se ocultan sin búsqueda.");
        assertFalse(piuraIds.contains(fullyPaidButStillActiveId),
                "Un préstamo con todas sus cuotas pagadas no debe aparecer aunque su estado histórico siga ACTIVO.");
        assertFalse(piuraIds.contains(judicialLoanId), "Los préstamos judiciales se ocultan sin búsqueda.");
        assertFalse(piuraIds.contains(otherAgencyLoanId),
                "Los préstamos de otras agencias se ocultan en la cartera inicial.");

        TestRestTemplate chimbote = rest.withBasicAuth("asesor.chimbote", "TestPass123!");
        ResponseEntity<List> chimboteDefault = chimbote.getForEntity(
                "http://localhost:" + port + "/api/loans", List.class);
        List<Long> chimboteIds = loanIds(chimboteDefault.getBody());
        assertTrue(chimboteIds.contains(otherAgencyLoanId),
                "La misma regla debe mostrar en Chimbote sus propios préstamos del mes.");
        assertFalse(chimboteIds.contains(currentMonthLoanId));
        assertFalse(chimboteIds.contains(activeLoanWithNextInstallmentNextMonthId));
        assertFalse(chimboteIds.contains(overdueLoanId));
        assertFalse(chimboteIds.contains(fullyPaidButStillActiveId));

        String dni = clients.findById(clientId).orElseThrow().dni;
        ResponseEntity<List> searched = piura.getForEntity(
                "http://localhost:" + port + "/api/loans?document=" + dni, List.class);
        assertEquals(200, searched.getStatusCode().value());
        assertEquals(7, loanIds(searched.getBody()).size(),
                "La búsqueda explícita sí debe encontrar préstamos de otras sedes y estados ocultos.");
    }

    private Long createLoan(String agency) {
        ResponseEntity<Map> response = send(agency, "/api/loans", "100");
        assertEquals(200, response.getStatusCode().value(), response.toString());
        return ((Number) response.getBody().get("id")).longValue();
    }

    private void setFirstDueDate(Long loanId, java.time.LocalDate dueDate) {
        Installment first = installments.findByLoanIdOrderByNumber(loanId).getFirst();
        first.dueDate = dueDate;
        installments.saveAndFlush(first);
    }

    private void markInstallmentsPaid(Long loanId) {
        List<Installment> rows = installments.findByLoanIdOrderByNumber(loanId);
        for (Installment row : rows) {
            row.principalPaid = row.principalDue;
            row.interestPaid = row.interestDue;
            row.insurancePaid = row.insuranceDue;
            row.status = "PAGADA";
        }
        installments.saveAllAndFlush(rows);
    }

    private static List<Long> loanIds(List<?> body) {
        assertNotNull(body);
        return body.stream()
                .map(item -> ((Map<?, ?>) item).get("id"))
                .map(value -> ((Number) value).longValue())
                .toList();
    }

}
