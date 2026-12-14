package pe.financiera.prestamos;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

final class InstallmentLateFee {
    private static final BigDecimal DAILY_RATE = new BigDecimal("0.01");

    private InstallmentLateFee() {}

    static BigDecimal pending(Installment installment, LocalDate date) {
        if (!installment.lateFeeEnabled || installment.dueDate == null
                || !date.isAfter(installment.dueDate)) {
            return BigDecimal.ZERO;
        }

        LocalDate firstDay = installment.dueDate.plusDays(1);
        if (installment.lateFeeResumeOn != null && installment.lateFeeResumeOn.isAfter(firstDay)) {
            firstDay = installment.lateFeeResumeOn;
        }
        long days = Math.max(0, ChronoUnit.DAYS.between(firstDay, date) + 1);
        BigDecimal accrued = installment.scheduledOutstanding().max(BigDecimal.ZERO)
                .multiply(DAILY_RATE).multiply(BigDecimal.valueOf(days));
        return installment.lateFeeBalance.add(accrued).setScale(2, RoundingMode.HALF_UP);
    }

    static BigDecimal applyPayment(Installment installment, LocalDate date, BigDecimal remaining) {
        if (!installment.lateFeeEnabled || !date.isAfter(installment.dueDate)) {
            return BigDecimal.ZERO;
        }

        BigDecimal pending = pending(installment, date);
        BigDecimal applied = remaining.min(pending);
        installment.lateFeeBalance = pending.subtract(applied);
        installment.lateFeePaid = installment.lateFeePaid.add(applied);
        installment.lateFeeResumeOn = date.withDayOfMonth(1).plusMonths(1);
        return applied;
    }
}
