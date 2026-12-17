package pe.financiera.prestamos;

import java.time.LocalDate;
import java.util.List;

final class LoanCollectionStatus {
    private LoanCollectionStatus() {}

    static String forLoan(Loan loan, List<Installment> schedule, LocalDate today) {
        if (!"ACTIVO".equals(loan.status)) return loan.status;
        LocalDate cutoff = today.minusDays(360);
        for (Installment row : schedule) {
            if (row.dueDate != null && row.dueDate.isBefore(cutoff)
                    && row.outstandingOn(today).signum() > 0) return "JUDICIAL";
        }
        return loan.status;
    }
}
