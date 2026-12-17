package pe.financiera.prestamos;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

final class InstallmentLateFee {
    private static final BigDecimal DAILY_RATE = new BigDecimal("0.01");

    private InstallmentLateFee() {}

    /**
     * Calcula mora simple: saldo vencido x 1% x días de atraso.
     * La mora acumulada nunca se incorpora a la base diaria (no hay capitalización).
     */
    static BigDecimal pending(Installment installment, LocalDate date) {
        if (installment == null || !installment.lateFeeEnabled || installment.dueDate == null
                || date == null || !date.isAfter(installment.dueDate)) {
            return BigDecimal.ZERO;
        }

        LocalDate firstDay = installment.dueDate.plusDays(1);
        if (installment.lateFeeResumeOn != null && installment.lateFeeResumeOn.isAfter(firstDay)) {
            firstDay = installment.lateFeeResumeOn;
        }
        long days = Math.max(0, ChronoUnit.DAYS.between(firstDay, date) + 1);

        // La tasa diaria se aplica únicamente al saldo de capital/interés/seguro
        // aún pendiente. Se multiplica por los días: la mora no genera más mora.
        BigDecimal scheduledBalance = installment.scheduledOutstanding().max(BigDecimal.ZERO);
        BigDecimal dailyFee = scheduledBalance.multiply(DAILY_RATE);
        BigDecimal accrued = dailyFee.multiply(BigDecimal.valueOf(days));
        BigDecimal frozenUnpaidFee = installment.lateFeeBalance != null
                ? installment.lateFeeBalance.max(BigDecimal.ZERO)
                : BigDecimal.ZERO;

        return frozenUnpaidFee.add(accrued).setScale(2, RoundingMode.HALF_UP);
    }

    static BigDecimal applyPayment(
            Installment installment,
            LocalDate date,
            BigDecimal remaining,
            boolean amortizedScheduledDebt) {
        if (!installment.lateFeeEnabled || !date.isAfter(installment.dueDate)) {
            return BigDecimal.ZERO;
        }

        BigDecimal pending = pending(installment, date);
        BigDecimal applied = remaining.max(BigDecimal.ZERO).min(pending);
        installment.lateFeeBalance = pending.subtract(applied);
        installment.lateFeePaid = installment.lateFeePaid.add(applied);

        // Solo se congela la mora del mes cuando el pago redujo el saldo de la cuota
        // (capital, interés o seguro). Pagar únicamente mora no debe detener su cálculo.
        if (amortizedScheduledDebt) {
            installment.lateFeeResumeOn = date.withDayOfMonth(1).plusMonths(1);
        } else if (applied.signum() > 0) {
            // Si solo se pagó mora, fija el corte al día siguiente para no duplicar
            // lo ya acumulado y continuar cobrando desde el día posterior. No adelantes
            // una pausa mensual que ya se haya activado por una amortización previa.
            LocalDate nextAccrualDay = date.plusDays(1);
            if (installment.lateFeeResumeOn == null
                    || installment.lateFeeResumeOn.isBefore(nextAccrualDay)) {
                installment.lateFeeResumeOn = nextAccrualDay;
            }
        }
        return applied;
    }
}
