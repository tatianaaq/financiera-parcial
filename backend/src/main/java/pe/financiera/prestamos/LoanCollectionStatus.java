package pe.financiera.prestamos;

import java.time.LocalDate;
import java.util.List;

final class LoanCollectionStatus {
    private static final int JUDICIAL_AFTER_DAYS = 360;

    private LoanCollectionStatus() {}

    static String forLoan(Loan loan, List<Installment> schedule, LocalDate today) {
        if (!"ACTIVO".equals(loan.status)) return loan.status;

        LocalDate cutoff = today.minusDays(JUDICIAL_AFTER_DAYS);
        boolean pending = false;
        for (Installment row : schedule) {
            if (row.outstandingOn(today).signum() <= 0) continue;
            pending = true;
            if (row.dueDate != null && row.dueDate.isBefore(cutoff)) return "JUDICIAL";
        }
        return !schedule.isEmpty() && !pending ? "FINALIZADO" : loan.status;
    }
}
