package pe.financiera.prestamos;

import java.math.BigDecimal;
import java.math.RoundingMode;

final class CashPaymentRounding {
    private CashPaymentRounding() {}

    static BigDecimal downToTenCents(BigDecimal amount) {
        return amount.setScale(1, RoundingMode.DOWN).setScale(2);
    }
}
