package pe.financiera.prestamos;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

final class InstallmentLateFee {
    private static final BigDecimal DAILY_RATE = new BigDecimal("0.01");
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final int MONEY_SCALE = 2;

    private InstallmentLateFee() {}

    /**
     * Mora diaria simple por defecto. La modalidad compuesta académica se habilita
     * con ACADEMIC_COMPOUND_LATE_FEE=true.
     *
     * Empieza el día siguiente al vencimiento. La base de capitalización es
     * el saldo programado pendiente más la mora pendiente ya acumulada.
     * La fórmula equivale a aplicar diariamente el 1 % sobre la deuda del día
     * anterior; el resultado monetario se redondea a céntimos.
     *
     * Si hubo una amortización de la cuota, lateFeeResumeOn conserva la mora
     * acumulada y posterga nuevos cargos hasta la fecha indicada.
     */
    static BigDecimal pending(Installment installment, LocalDate date) {
        if (installment == null || !installment.lateFeeEnabled || installment.dueDate == null
                || date == null || !date.isAfter(installment.dueDate)) {
            return BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        }

        BigDecimal scheduledBalance = installment.scheduledOutstanding()
                .max(BigDecimal.ZERO)
                .setScale(MONEY_SCALE, RoundingMode.HALF_UP);

        BigDecimal frozenUnpaidFee = installment.lateFeeBalance != null
                ? installment.lateFeeBalance.max(BigDecimal.ZERO)
                : BigDecimal.ZERO;
        frozenUnpaidFee = frozenUnpaidFee.setScale(MONEY_SCALE, RoundingMode.HALF_UP);

        LocalDate firstDay = installment.dueDate.plusDays(1);
        if (installment.lateFeeResumeOn != null && installment.lateFeeResumeOn.isAfter(firstDay)) {
            firstDay = installment.lateFeeResumeOn;
        }

        if (date.isBefore(firstDay) || (scheduledBalance.signum() == 0 && frozenUnpaidFee.signum() == 0)) {
            return frozenUnpaidFee;
        }

        long days = ChronoUnit.DAYS.between(firstDay, date) + 1;
        // La capitalización solo se habilita expresamente en el entorno académico.
        String academicCompound = System.getProperty("ACADEMIC_COMPOUND_LATE_FEE",
                System.getenv("ACADEMIC_COMPOUND_LATE_FEE"));
        if (!Boolean.parseBoolean(academicCompound)) {
            return frozenUnpaidFee.add(scheduledBalance.multiply(DAILY_RATE)
                    .multiply(BigDecimal.valueOf(days))).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        }
        BigDecimal debtAtStart = scheduledBalance.add(frozenUnpaidFee);
        BigDecimal factor = ONE.add(DAILY_RATE).pow(Math.toIntExact(days), MathContext.DECIMAL64);
        BigDecimal totalDebt = debtAtStart.multiply(factor);

        return totalDebt.subtract(scheduledBalance)
                .max(BigDecimal.ZERO)
                .setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    static BigDecimal applyPayment(
            Installment installment,
            LocalDate date,
            BigDecimal remaining,
            boolean amortizedScheduledDebt) {
        if (!installment.lateFeeEnabled || installment.dueDate == null
                || !date.isAfter(installment.dueDate)) {
            return BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        }

        BigDecimal pending = pending(installment, date);
        BigDecimal applied = remaining.max(BigDecimal.ZERO).min(pending);
        installment.lateFeeBalance = pending.subtract(applied).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        installment.lateFeePaid = installment.lateFeePaid.add(applied).setScale(MONEY_SCALE, RoundingMode.HALF_UP);

        // La amortización del saldo programado congela nuevos cargos hasta el
        // primer día del mes siguiente, conservando la mora ya acumulada.
        if (amortizedScheduledDebt) {
            installment.lateFeeResumeOn = date.withDayOfMonth(1).plusMonths(1);
        } else if (applied.signum() > 0) {
            // Un pago aplicado solo a mora no pausa el cálculo sobre el saldo
            // programado; evita volver a cobrar el mismo día.
            LocalDate nextAccrualDay = date.plusDays(1);
            if (installment.lateFeeResumeOn == null
                    || installment.lateFeeResumeOn.isBefore(nextAccrualDay)) {
                installment.lateFeeResumeOn = nextAccrualDay;
            }
        }
        return applied;
    }
}
