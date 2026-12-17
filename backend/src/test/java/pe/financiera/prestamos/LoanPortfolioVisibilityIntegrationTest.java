package pe.financiera.prestamos;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:loan_portfolio_visibility;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "app.seed.enabled=true",
        "app.seed-password=PortfolioTest123!",
        "app.admin.password=PortfolioTest123!",
        "dni.api.key="
})
class LoanPortfolioVisibilityIntegrationTest {
    private static final AtomicInteger DNI_SEQUENCE = new AtomicInteger(80_000_000);

    @Autowired TestRestTemplate rest;
    @Autowired AgencyRepository agencies;
    @Autowired UserRepository users;
    @Autowired ClientRepository clients;
    @Autowired LoanRepository loans;
    @Autowired InstallmentRepository installments;
    @LocalServerPort int port;

    @Test
    void advisorSeesOwnActiveAndOverdueLoansByDefaultAndCanFindOtherStatusesAcrossAgencies() {
        LocalDate today = LoanCalendar.todayInLima();
        Agency trujillo = agencies.findByName("Trujillo").orElseThrow();
        Agency chimbote = agencies.findByName("Chimbote").orElseThrow();
        AppUser creator = users.findByUsername("asesor.trujillo").orElseThrow();

        Loan activeThisMonth = createLoan(trujillo, creator, "CARTERA_ACTIVO_MES_ACTUAL",
                today, "ACTIVO", false);
        Loan activeNextMonth = createLoan(trujillo, creator, "CARTERA_ACTIVO_SIGUIENTE_MES", today.plusMonths(1).withDayOfMonth(15), "ACTIVO", false);
        Loan overdue = createLoan(trujillo, creator, "CARTERA_MOROSO", today.minusMonths(2), "ACTIVO", false);
        Loan paid = createLoan(trujillo, creator, "CARTERA_PAGADO", today.plusDays(2), "PAGADO", false);
        Loan judicial = createLoan(trujillo, creator, "CARTERA_JUDICIAL", today.minusDays(10), "JUDICIAL", false);
        Loan otherAgency = createLoan(chimbote, creator, "CARTERA_OTRA_SEDE", today.plusDays(2), "ACTIVO", false);
        Loan staleActiveButFullyPaid = createLoan(trujillo, creator, "CARTERA_SALDADO", today.plusDays(2), "ACTIVO", true);

        TestRestTemplate advisor = rest.withBasicAuth("asesor.trujillo", "PortfolioTest123!");
        String api = "http://localhost:" + port + "/api";

        List<Map> defaultPortfolio = advisor.getForObject(api + "/loans", List.class);
        assertNotNull(defaultPortfolio);
        Set<Long> defaultIds = ids(defaultPortfolio);

        assertTrue(defaultIds.contains(activeThisMonth.id),
                "Un préstamo ACTIVO de la sede debe aparecer en la cartera inicial.");
        assertFalse(defaultIds.contains(activeNextMonth.id),
                "Un préstamo cuya próxima cuota vence el próximo mes no debe aparecer en la cartera inicial.");
        assertTrue(defaultIds.contains(overdue.id),
                "Un préstamo con cuota vencida debe aparecer como moroso.");
        assertFalse(defaultIds.contains(paid.id), "Los préstamos pagados no deben aparecer en la cartera inicial.");
        assertFalse(defaultIds.contains(judicial.id), "Los préstamos judiciales no deben aparecer en la cartera inicial.");
        assertFalse(defaultIds.contains(otherAgency.id), "Los préstamos de otras sedes no deben aparecer sin búsqueda.");
        assertFalse(defaultIds.contains(staleActiveButFullyPaid.id),
                "Un préstamo sin saldo no debe aparecer aunque conserve el estado histórico ACTIVO.");

        List<Map> overdueFilter = advisor.getForObject(api + "/loans?portfolioFilter=MOROSO", List.class);
        assertTrue(ids(overdueFilter).contains(overdue.id), "El filtro Morosos debe mostrar cuotas vencidas.");
        assertFalse(ids(overdueFilter).contains(activeThisMonth.id), "El filtro Morosos no debe incluir préstamos al día.");
        assertFalse(ids(overdueFilter).contains(judicial.id), "Un préstamo judicial no debe mezclarse con Morosos.");

        List<Map> currentMonthFilter = advisor.getForObject(api + "/loans?portfolioFilter=VIGENTE_MES", List.class);
        assertTrue(ids(currentMonthFilter).contains(activeThisMonth.id), "El filtro Vigente este mes debe mostrar cuotas del mes actual.");
        assertFalse(ids(currentMonthFilter).contains(overdue.id), "El filtro Vigente este mes debe excluir préstamos morosos.");
        assertFalse(ids(currentMonthFilter).contains(activeNextMonth.id), "El filtro Vigente este mes debe excluir cuotas de meses futuros.");

        List<Map> paidFilter = advisor.getForObject(api + "/loans?portfolioFilter=PAGADO", List.class);
        assertTrue(ids(paidFilter).contains(paid.id), "El filtro Pagados debe mostrar préstamos pagados.");
        assertFalse(ids(paidFilter).contains(judicial.id), "Un préstamo judicial no debe mezclarse con Pagados.");
        List<Map> judicialFilter = advisor.getForObject(api + "/loans?portfolioFilter=JUDICIAL", List.class);
        assertTrue(ids(judicialFilter).contains(judicial.id), "El filtro Judiciales debe mostrar préstamos judiciales.");
        assertFalse(ids(judicialFilter).contains(paid.id), "Un préstamo pagado no debe mezclarse con Judiciales.");

        List<Map> otherAgencySearch = advisor.getForObject(
                api + "/loans?name=CARTERA_OTRA_SEDE", List.class);
        assertTrue(ids(otherAgencySearch).contains(otherAgency.id),
                "La búsqueda explícita debe permitir localizar préstamos de otra sede.");

        List<Map> paidSearch = advisor.getForObject(api + "/loans?name=CARTERA_PAGADO", List.class);
        assertTrue(ids(paidSearch).contains(paid.id),
                "La búsqueda explícita debe permitir consultar préstamos pagados.");

        List<Map> judicialSearch = advisor.getForObject(api + "/loans?name=CARTERA_JUDICIAL", List.class);
        assertTrue(ids(judicialSearch).contains(judicial.id),
                "La búsqueda explícita debe permitir consultar préstamos judiciales.");
    }

    private Loan createLoan(Agency agency, AppUser creator, String label, LocalDate dueDate,
                            String loanStatus, boolean fullyPaid) {
        String dni = String.format("%08d", DNI_SEQUENCE.getAndIncrement());
        Client client = new Client();
        client.agency = agency;
        client.dni = dni;
        client.names = label;
        client.surnames = "PRUEBA";
        client = clients.saveAndFlush(client);

        Loan loan = new Loan();
        loan.client = client;
        loan.agency = agency;
        loan.createdBy = creator;
        loan.documentType = "DNI";
        loan.borrowerDocument = dni;
        loan.responsibleDni = dni;
        loan.borrowerName = label;
        loan.principal = new BigDecimal("100.00");
        loan.outstandingPrincipal = fullyPaid ? BigDecimal.ZERO : new BigDecimal("100.00");
        loan.installments = 1;
        loan.disbursedAt = dueDate.minusDays(29);
        loan.status = loanStatus;
        loan = loans.saveAndFlush(loan);

        Installment installment = new Installment();
        installment.loan = loan;
        installment.number = 1;
        installment.dueDate = dueDate;
        installment.principalDue = new BigDecimal("100.00");
        installment.interestDue = BigDecimal.ZERO;
        installment.insuranceDue = BigDecimal.ZERO;
        installment.principalPaid = fullyPaid ? new BigDecimal("100.00") : BigDecimal.ZERO;
        installment.interestPaid = BigDecimal.ZERO;
        installment.insurancePaid = BigDecimal.ZERO;
        installment.lateFeeEnabled = true;
        installment.status = fullyPaid ? "PAGADA" : "PENDIENTE";
        installments.saveAndFlush(installment);
        return loan;
    }

    private static Set<Long> ids(List<Map> rows) {
        return rows.stream()
                .map(row -> ((Number) row.get("id")).longValue())
                .collect(Collectors.toSet());
    }
}
