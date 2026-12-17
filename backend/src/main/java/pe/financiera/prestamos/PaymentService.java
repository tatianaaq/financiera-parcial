package pe.financiera.prestamos;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class PaymentService {

    private static final Set<String> ALLOWED_RECEIPT_TYPES = Set.of(
            "image/jpeg", "image/png", "image/webp", "application/pdf"
    );
    private static final long MAX_RECEIPT_BYTES = 5L * 1024L * 1024L; // 5 MB

    private final PaymentRepository paymentRepository;
    private final AllocationRepository allocationRepository;
    private final InstallmentRepository installmentRepository;
    private final LoanRepository loanRepository;
    private final MercadoPagoOrderRepository mercadoPagoOrderRepository;
    private final UserRepository userRepository;
    private final JdbcTemplate jdbcTemplate;
    private final RestTemplate restTemplate;
    private final String supabaseUrl;
    private final String supabaseServiceRoleKey;
    private final String storageBucket;

    public PaymentService(
            PaymentRepository paymentRepository,
            AllocationRepository allocationRepository,
            InstallmentRepository installmentRepository,
            LoanRepository loanRepository,
            MercadoPagoOrderRepository mercadoPagoOrderRepository,
            UserRepository userRepository,
            JdbcTemplate jdbcTemplate,
            @Value("${supabase.url:}") String supabaseUrl,
            @Value("${supabase.service-role-key:}") String supabaseServiceRoleKey,
            @Value("${supabase.storage-bucket:comprobantes-pagos}") String storageBucket) {
        this.paymentRepository = paymentRepository;
        this.allocationRepository = allocationRepository;
        this.installmentRepository = installmentRepository;
        this.loanRepository = loanRepository;
        this.mercadoPagoOrderRepository = mercadoPagoOrderRepository;
        this.userRepository = userRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.restTemplate = new RestTemplate();
        this.supabaseUrl = supabaseUrl;
        this.supabaseServiceRoleKey = supabaseServiceRoleKey;
        this.storageBucket = storageBucket;
    }

    @Transactional
    public Payment processApprovedMercadoPagoOrder(MercadoPagoOrder order, BigDecimal paidAmount, String operationRef) {
        return processApprovedMercadoPagoOrder(order, paidAmount, operationRef, "MERCADO_PAGO");
    }

    @Transactional
    public Payment processApprovedMercadoPagoOrder(
            MercadoPagoOrder order,
            BigDecimal paidAmount,
            String operationRef,
            String paymentMethod
    ) {
        String normalizedMethod = paymentMethod == null ? "" : paymentMethod.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("MERCADO_PAGO", "YAPE").contains(normalizedMethod)) {
            throw new IllegalArgumentException("Medio de pago digital no válido.");
        }
        if (order == null) {
            throw new IllegalArgumentException("Orden de Mercado Pago requerida");
        }

        // Idempotencia: si ya existe un pago asociado a la orden o misma referencia, no duplicar
        if (order.payment != null) {
            return order.payment;
        }
        String effectiveRef = (operationRef != null && !operationRef.isBlank())
                ? operationRef.trim()
                : order.externalReference;

        if (effectiveRef != null && !effectiveRef.isBlank()) {
            Payment existing = findExistingPaymentByMethodAndReference(normalizedMethod, effectiveRef);
            if (existing != null) {
                order.status = "PAID";
                order.payment = existing;
                mercadoPagoOrderRepository.save(order);
                return existing;
            }
        }

        Long installmentId = order.installment != null ? order.installment.id : null;
        Long loanId = order.loan != null ? order.loan.id : null;

        Installment installment = installmentRepository.findByIdForUpdate(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota asociada no encontrada"));
        Loan loan = loanRepository.findByIdForUpdate(loanId)
                .orElseThrow(() -> new IllegalArgumentException("Préstamo asociado no encontrado"));

        AppUser advisor = order.createdBy != null
                ? order.createdBy
                : (loan.createdBy != null ? loan.createdBy : userRepository.findById(1L).orElse(null));

        BigDecimal amount = paidAmount.setScale(2, RoundingMode.HALF_UP);
        LocalDate paidOn = LoanCalendar.todayInLima();
        validateInstallmentPriority(installment, paidOn);
        validateAmountAgainstInstallment(amount, installment, paidOn);

        Payment payment = new Payment();
        payment.loan = loan;
        payment.registeredBy = advisor;
        payment.paidAt = paidOn;
        payment.amount = amount;
        payment.method = normalizedMethod;
        payment.reference = effectiveRef;

        Payment savedPayment = paymentRepository.save(payment);
        applyAllocationAndUpdateBalances(savedPayment, installment, loan, amount);

        order.status = "PAID";
        order.payment = savedPayment;
        mercadoPagoOrderRepository.save(order);

        return savedPayment;
    }

    @Transactional
    public Payment registerCashPayment(Long installmentId, BigDecimal amountInput, String reference, AppUser currentUser, Boolean fullPayment) {
        Installment installment = installmentRepository.findByIdForUpdate(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada"));
        Loan loan = loanRepository.findByIdForUpdate(installment.loan.id)
                .orElseThrow(() -> new IllegalArgumentException("Préstamo no encontrado"));

        ensureNoActiveMercadoPagoOrder(installment.id);
        validateAdvisorAndAgency(currentUser, loan);
        BigDecimal amount = normalizeAndValidatePositiveAmount(amountInput);
        LocalDate paidOn = LoanCalendar.todayInLima();
        validateInstallmentPriority(installment, paidOn);
        validateAmountAgainstInstallment(amount, installment, paidOn);
        BigDecimal balance = installment.outstandingOn(paidOn).setScale(2, RoundingMode.HALF_UP);
        boolean settles = amount.compareTo(balance) == 0;
        if (Boolean.TRUE.equals(fullPayment) && !settles) {
            throw new PaymentConflictException("El saldo cambió. Actualiza los datos antes de cobrar.");
        }
        BigDecimal cashReceived = CashPaymentRounding.downToTenCents(amount);
        if (!settles && cashReceived.compareTo(amount) != 0) {
            throw new IllegalArgumentException("El abono parcial en efectivo debe ser múltiplo de S/ 0.10.");
        }

        String effectiveRef = (reference != null && !reference.isBlank())
                ? reference.trim()
                : "CASH-" + loan.id + "-" + installment.id + "-" + System.currentTimeMillis();

        if (findExistingPaymentByMethodAndReference("CASH", effectiveRef) != null) {
            throw new PaymentConflictException("Ya existe un pago en efectivo con esa referencia: " + effectiveRef);
        }

        Payment payment = new Payment();
        payment.loan = loan;
        payment.registeredBy = currentUser;
        payment.paidAt = paidOn;
        payment.amount = cashReceived;
        payment.cashRoundingAdjustment = amount.subtract(cashReceived);
        payment.method = "CASH";
        payment.reference = effectiveRef;

        Payment savedPayment = paymentRepository.save(payment);
        applyAllocationAndUpdateBalances(savedPayment, installment, loan, amount);
        registerCashIncome(savedPayment, currentUser);
        return savedPayment;
    }

    private void registerCashIncome(Payment payment, AppUser user) {
        // Serializa el ingreso con el cierre y con los desembolsos de la sucursal.
        jdbcTemplate.queryForObject(
                "SELECT id FROM agencies WHERE id=? AND enabled=true FOR UPDATE",
                Long.class, user.agency.id
        );
        List<Long> sessions = jdbcTemplate.queryForList(
                "SELECT id FROM cash_sessions WHERE agency_id=? AND status='OPEN' FOR UPDATE",
                Long.class, user.agency.id
        );
        if (sessions.isEmpty()) {
            throw new IllegalArgumentException(
                    "No puedes registrar un pago en efectivo: primero debes abrir la caja de la sucursal."
            );
        }
        if (payment.amount.signum() == 0) return;
        jdbcTemplate.update("""
                INSERT INTO cash_movements(
                    session_id, recorded_by_id, created_at, movement_type,
                    amount, description, request_key
                ) VALUES (?, ?, now(), 'INCOME', ?, ?, ?)
                """,
                sessions.get(0), user.id, payment.amount,
                "Pago en efectivo #" + payment.id + " - préstamo #" + payment.loan.id,
                "cash-payment-" + payment.id
        );
    }
    @Transactional
    public Payment registerTransferPayment(
            Long installmentId,
            BigDecimal amountInput,
            String operationCode,
            MultipartFile receiptFile,
            AppUser currentUser) {
        Installment installment = installmentRepository.findByIdForUpdate(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada"));
        Loan loan = loanRepository.findByIdForUpdate(installment.loan.id)
                .orElseThrow(() -> new IllegalArgumentException("Préstamo no encontrado"));

        ensureNoActiveMercadoPagoOrder(installment.id);
        validateAdvisorAndAgency(currentUser, loan);
        BigDecimal amount = normalizeAndValidatePositiveAmount(amountInput);
        LocalDate paidOn = LoanCalendar.todayInLima();
        validateInstallmentPriority(installment, paidOn);
        validateAmountAgainstInstallment(amount, installment, paidOn);

        if (operationCode == null || operationCode.isBlank()) {
            throw new IllegalArgumentException("El código de operación es obligatorio para transferencias");
        }
        String normalizedRef = operationCode.trim().toUpperCase(Locale.ROOT);
        if (normalizedRef.length() > 255) {
            throw new IllegalArgumentException("El código de operación no puede exceder 255 caracteres.");
        }
        if (findExistingPaymentByMethodAndReference("TRANSFER", normalizedRef) != null) {
            throw new PaymentConflictException("Ya existe un pago registrado con el código de operación: " + normalizedRef);
        }

        validateReceiptFile(receiptFile);
        String storagePath = uploadReceiptToSupabase(loan.id, installment.id, receiptFile);

        Payment payment = new Payment();
        payment.loan = loan;
        payment.registeredBy = currentUser;
        payment.paidAt = paidOn;
        payment.amount = amount;
        payment.method = "TRANSFER";
        payment.reference = normalizedRef;
        payment.receiptImageData = storagePath;

        Payment savedPayment = paymentRepository.save(payment);
        applyAllocationAndUpdateBalances(savedPayment, installment, loan, amount);
        return savedPayment;
    }

    @Transactional(readOnly = true)
    public List<PaymentHistoryItem> getLoanPaymentsHistory(Long loanId, AppUser actor) {
        if (actor == null || !actor.enabled) throw new AccessDeniedException("Usuario no autenticado.");
        Loan loan = loanRepository.findById(loanId)
                .orElseThrow(() -> new IllegalArgumentException("Préstamo no encontrado: " + loanId));
        String actorRole = actor.role == null ? "" : actor.role.trim().toUpperCase(Locale.ROOT).replaceFirst("^ROLE_", "");
        if (!"ADMIN".equals(actorRole) && (!"ADVISOR".equals(actorRole)
                || actor.agency == null || !actor.agency.enabled || loan.agency == null)) {
            throw new AccessDeniedException("No tienes acceso al historial de pagos de este préstamo.");
        }
        List<Payment> payments = paymentRepository.findByLoanIdOrderByPaidAtDesc(loanId);
        if (payments.isEmpty()) return List.of();

        List<Long> paymentIds = payments.stream().map(payment -> payment.id).toList();
        Map<Long, PaymentAllocation> allocationByPaymentId = allocationRepository
                .findByPayment_IdIn(paymentIds).stream()
                .collect(Collectors.toMap(
                        allocation -> allocation.payment.id,
                        Function.identity(),
                        (first, ignored) -> first
                ));

        return payments.stream().map(payment -> {
            PaymentAllocation allocation = allocationByPaymentId.get(payment.id);
            Installment installment = allocation != null ? allocation.installment : null;
            
            return new PaymentHistoryItem(
        payment.id,
        payment.paidAt,
        payment.amount,
        payment.cashRoundingAdjustment,
        payment.method,
        installment != null ? installment.id : null,
        installment != null ? installment.number : null,
        payment.reference,
        allocation != null ? "APLICADO" : "REGISTRADO",
        payment.receiptImageData,

        allocation != null
                ? allocation.principalAmount : null,

        allocation != null
                ? allocation.interestAmount : null,

        allocation != null
                ? allocation.insuranceAmount : null,

        allocation != null
                ? allocation.lateFeeAmount : null
);
        }).toList();
    }

    private Payment findExistingPaymentByMethodAndReference(String method, String reference) {
        if (reference == null || reference.isBlank()) {
            return null;
        }
        return paymentRepository.findFirstByMethodIgnoreCaseAndReferenceIgnoreCase(method, reference)
                .orElse(null);
    }

    private void ensureNoActiveMercadoPagoOrder(Long installmentId) {
        boolean hasActiveOrder = mercadoPagoOrderRepository
                .findFirstByInstallment_IdAndStatusInOrderByCreatedAtDesc(
                        installmentId,
                        List.of("CREATING", "PENDING", "PROCESSING", "CANCELING")
                )
                .isPresent();
        if (hasActiveOrder) {
            throw new PaymentConflictException(
                    "Esta cuota tiene un pago digital en proceso. Consulta o concilia esa orden antes de registrar efectivo o transferencia."
            );
        }
    }

    private void validateAdvisorAndAgency(AppUser user, Loan loan) {
        String role = user == null || user.role == null ? "" : user.role.trim().toUpperCase(Locale.ROOT).replaceFirst("^ROLE_", "");
        if (user == null || !user.enabled || !"ADVISOR".equals(role)
                || user.agency == null || !user.agency.enabled)
            throw new AccessDeniedException("Se requiere un asesor autenticado de una sucursal habilitada.");
        String loanStatus = LoanCollectionStatus.forLoan(loan, installmentRepository.findByLoanIdOrderByNumber(loan.id), LoanCalendar.todayInLima());
        if (Set.of("JUDICIAL", "FINALIZADO", "PAGADO", "PAGADA", "CANCELADO", "CERRADO").contains(loanStatus)) {
            throw new IllegalArgumentException("El préstamo no admite nuevos pagos por su estado actual.");
        }
        Long loanAgencyId = loan.agency != null ? loan.agency.id : null;
        if (loanAgencyId == null || loan.agency == null || !loan.agency.enabled) {
            throw new AccessDeniedException("La sede del préstamo no está habilitada.");
        }
    }

    private BigDecimal normalizeAndValidatePositiveAmount(BigDecimal amountInput) {
        if (amountInput == null || amountInput.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("El importe del pago debe ser mayor que cero");
        }
        if (amountInput.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("El importe debe tener como máximo dos decimales.");
        }
        return amountInput.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Orden obligatorio de cobro: solo puede pagarse la primera cuota con saldo.
     * Un abono parcial no libera las cuotas posteriores; la cuota anterior debe
     * quedar completamente saldada, incluida la mora pendiente.
     */
    public void validateInstallmentPriority(Installment target, LocalDate date) {
        if (target == null || target.loan == null || target.loan.id == null) {
            throw new IllegalArgumentException("No se pudo identificar el préstamo de la cuota.");
        }
        Installment previousPending = installmentRepository.findByLoanIdOrderByNumber(target.loan.id).stream()
                .filter(row -> row.number < target.number)
                .filter(row -> row.outstandingOn(date).signum() > 0)
                .min(java.util.Comparator.comparingInt(row -> row.number))
                .orElse(null);
        if (previousPending != null) {
            throw new PaymentConflictException(
                    "Prioridad de pago: primero debes cancelar completamente la cuota "
                            + previousPending.number + ". Después podrás pagar la cuota " + target.number + "."
            );
        }
    }

    private void validateAmountAgainstInstallment(BigDecimal amount, Installment installment, LocalDate paidOn) {
        BigDecimal outstanding = installment.outstandingOn(paidOn).setScale(2, RoundingMode.HALF_UP);
        if (outstanding.compareTo(BigDecimal.ZERO) <= 0) {
            throw new PaymentConflictException("La cuota ya no tiene saldo pendiente");
        }
        if (amount.compareTo(outstanding) > 0) {
            throw new IllegalArgumentException("El importe (" + amount + ") supera el saldo pendiente de la cuota (" + outstanding + ")");
        }
    }

    private void validateReceiptFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Debe adjuntar el comprobante de transferencia (imagen o PDF)");
        }
        if (file.getSize() > MAX_RECEIPT_BYTES) {
            throw new IllegalArgumentException("El comprobante excede el tamaño máximo permitido de 5 MB");
        }
        String contentType = file.getContentType();
        if (contentType == null || !ALLOWED_RECEIPT_TYPES.contains(contentType.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Formato de comprobante no permitido. Use JPG, PNG, WEBP o PDF");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException exception) {
            throw new IllegalArgumentException("No se pudo leer el comprobante adjunto.", exception);
        }
        if (!matchesContentType(contentType, content)) {
            throw new IllegalArgumentException("El contenido del comprobante no coincide con el formato declarado.");
        }
    }

    private boolean matchesContentType(String contentType, byte[] content) {
        return switch (contentType.toLowerCase(Locale.ROOT)) {
            case "application/pdf" -> containsPdfHeader(content);
            case "image/png" -> startsWith(content,
                    new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a});
            case "image/jpeg" -> content.length >= 3
                    && (content[0] & 0xff) == 0xff
                    && (content[1] & 0xff) == 0xd8
                    && (content[2] & 0xff) == 0xff;
            case "image/webp" -> content.length >= 12
                    && content[0] == 'R' && content[1] == 'I' && content[2] == 'F' && content[3] == 'F'
                    && content[8] == 'W' && content[9] == 'E' && content[10] == 'B' && content[11] == 'P';
            default -> false;
        };
    }

    private boolean startsWith(byte[] content, byte[] signature) {
        if (content.length < signature.length) return false;
        for (int index = 0; index < signature.length; index++) {
            if (content[index] != signature[index]) return false;
        }
        return true;
    }

    private boolean containsPdfHeader(byte[] content) {
        byte[] signature = new byte[]{'%', 'P', 'D', 'F', '-'};
        int lastStart = Math.min(content.length - signature.length, 1024);
        for (int start = 0; start <= lastStart; start++) {
            boolean found = true;
            for (int index = 0; index < signature.length; index++) {
                if (content[start + index] != signature[index]) {
                    found = false;
                    break;
                }
            }
            if (found) return true;
        }
        return false;
    }

    private String uploadReceiptToSupabase(Long loanId, Long installmentId, MultipartFile file) {
        if (supabaseUrl == null || supabaseUrl.isBlank() || supabaseServiceRoleKey == null || supabaseServiceRoleKey.isBlank()) {
            throw new IllegalStateException("Supabase Storage no está configurado en las variables de entorno");
        }
        String originalName = file.getOriginalFilename() != null
                ? file.getOriginalFilename().replaceAll("[^a-zA-Z0-9._-]", "_")
                : "comprobante";
        String objectPath = "loans/" + loanId + "/installments/" + installmentId + "/" + UUID.randomUUID() + "-" + originalName;
        String uploadUrl = supabaseUrl.replaceAll("/+$", "") + "/storage/v1/object/" + storageBucket + "/" + objectPath;

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(supabaseServiceRoleKey);
        headers.set("apikey", supabaseServiceRoleKey);
        headers.setContentType(MediaType.parseMediaType(file.getContentType()));

        try {
            HttpEntity<byte[]> requestEntity = new HttpEntity<>(file.getBytes(), headers);
            ResponseEntity<String> response = restTemplate.exchange(uploadUrl, HttpMethod.PUT, requestEntity, String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("Error al subir comprobante a Supabase Storage: " + response.getStatusCode());
            }
            return storageBucket + "/" + objectPath;
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo almacenar el comprobante en Supabase Storage", e);
        }
    }

    private void applyAllocationAndUpdateBalances(Payment payment, Installment installment, Loan loan, BigDecimal amount) {
        BigDecimal remaining = amount;

        BigDecimal insDue = installment.insuranceDue != null ? installment.insuranceDue : BigDecimal.ZERO;
        BigDecimal insPaid = installment.insurancePaid != null ? installment.insurancePaid : BigDecimal.ZERO;
        BigDecimal insurancePending = insDue.subtract(insPaid).max(BigDecimal.ZERO);
        BigDecimal insuranceAlloc = remaining.min(insurancePending).setScale(2, RoundingMode.HALF_UP);
        remaining = remaining.subtract(insuranceAlloc);

        BigDecimal intDue = installment.interestDue != null ? installment.interestDue : BigDecimal.ZERO;
        BigDecimal intPaid = installment.interestPaid != null ? installment.interestPaid : BigDecimal.ZERO;
        BigDecimal interestPending = intDue.subtract(intPaid).max(BigDecimal.ZERO);
        BigDecimal interestAlloc = remaining.min(interestPending).setScale(2, RoundingMode.HALF_UP);
        remaining = remaining.subtract(interestAlloc);

        BigDecimal priDue = installment.principalDue != null ? installment.principalDue : BigDecimal.ZERO;
        BigDecimal priPaid = installment.principalPaid != null ? installment.principalPaid : BigDecimal.ZERO;
        BigDecimal principalPending = priDue.subtract(priPaid).max(BigDecimal.ZERO);
        BigDecimal principalAlloc = remaining.min(principalPending).setScale(2, RoundingMode.HALF_UP);
        boolean amortizedScheduledDebt = insuranceAlloc.add(interestAlloc).add(principalAlloc)
                .compareTo(BigDecimal.ZERO) > 0;
        BigDecimal lateFeeAlloc = InstallmentLateFee.applyPayment(
                installment, payment.paidAt, remaining.subtract(principalAlloc), amortizedScheduledDebt);

        installment.insurancePaid = insPaid.add(insuranceAlloc);
        installment.interestPaid = intPaid.add(interestAlloc);
        installment.principalPaid = priPaid.add(principalAlloc);

        if (installment.outstandingOn(payment.paidAt).signum() == 0) {
            installment.status = "PAGADA";
        }
        installmentRepository.save(installment);

        // Actualizar capital pendiente únicamente por el capital amortizado.
        if (principalAlloc.compareTo(BigDecimal.ZERO) > 0 && loan.outstandingPrincipal != null) {
            loan.outstandingPrincipal = loan.outstandingPrincipal.subtract(principalAlloc).max(BigDecimal.ZERO);
        }

        // El préstamo pasa a PAGADO solo cuando todas sus cuotas, incluida la mora,
        // quedaron completamente saldadas.
        boolean allInstallmentsSettled = installmentRepository.findByLoanIdOrderByNumber(loan.id).stream()
                .allMatch(row -> row.outstandingOn(payment.paidAt).signum() <= 0);
        if (allInstallmentsSettled) {
            loan.status = "PAGADO";
        }
        if (principalAlloc.compareTo(BigDecimal.ZERO) > 0 || allInstallmentsSettled) {
            loanRepository.save(loan);
        }

        PaymentAllocation allocation = new PaymentAllocation();
        allocation.payment = payment;
        allocation.installment = installment;
        allocation.principalAmount = principalAlloc;
        allocation.interestAmount = interestAlloc;
        allocation.insuranceAmount = insuranceAlloc;
        allocation.lateFeeAmount = lateFeeAlloc;
        allocationRepository.save(allocation);
    }
}

class PaymentConflictException extends RuntimeException {
    PaymentConflictException(String message) {
        super(message);
    }
}
