package pe.financiera.prestamos;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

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
            @Value("${supabase.url:}") String supabaseUrl,
            @Value("${supabase.service-role-key:}") String supabaseServiceRoleKey,
            @Value("${supabase.storage-bucket:comprobantes-pagos}") String storageBucket) {
        this.paymentRepository = paymentRepository;
        this.allocationRepository = allocationRepository;
        this.installmentRepository = installmentRepository;
        this.loanRepository = loanRepository;
        this.mercadoPagoOrderRepository = mercadoPagoOrderRepository;
        this.userRepository = userRepository;
        this.restTemplate = new RestTemplate();
        this.supabaseUrl = supabaseUrl;
        this.supabaseServiceRoleKey = supabaseServiceRoleKey;
        this.storageBucket = storageBucket;
    }

    @Transactional
    public Payment processApprovedMercadoPagoOrder(MercadoPagoOrder order, BigDecimal paidAmount, String operationRef) {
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
            Payment existing = findExistingPaymentByMethodAndReference("MERCADO_PAGO", effectiveRef);
            if (existing != null) {
                order.status = "APPROVED";
                order.payment = existing;
                mercadoPagoOrderRepository.save(order);
                return existing;
            }
        }

        Long installmentId = order.installment != null ? order.installment.id : null;
        Long loanId = order.loan != null ? order.loan.id : null;

        Installment installment = installmentRepository.findById(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota asociada no encontrada"));
        Loan loan = loanRepository.findById(loanId)
                .orElseThrow(() -> new IllegalArgumentException("Préstamo asociado no encontrado"));

        AppUser advisor = order.createdBy != null
                ? order.createdBy
                : (loan.createdBy != null ? loan.createdBy : userRepository.findById(1L).orElse(null));

        BigDecimal amount = paidAmount.setScale(2, RoundingMode.HALF_UP);
        validateAmountAgainstInstallment(amount, installment);

        Payment payment = new Payment();
        payment.loan = loan;
        payment.registeredBy = advisor;
        payment.paidAt = LocalDate.now();
        payment.amount = amount;
        payment.method = "MERCADO_PAGO";
        payment.reference = effectiveRef;

        Payment savedPayment = paymentRepository.save(payment);
        applyAllocationAndUpdateBalances(savedPayment, installment, loan, amount);

        order.status = "APPROVED";
        order.payment = savedPayment;
        mercadoPagoOrderRepository.save(order);

        return savedPayment;
    }

    @Transactional
    public Payment registerCashPayment(Long installmentId, BigDecimal amountInput, String reference, AppUser currentUser) {
        Installment installment = installmentRepository.findById(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada"));
        Loan loan = loanRepository.findById(installment.loan.id)
                .orElseThrow(() -> new IllegalArgumentException("Préstamo no encontrado"));

        validateAdvisorAndAgency(currentUser, loan);
        BigDecimal amount = normalizeAndValidatePositiveAmount(amountInput);
        validateAmountAgainstInstallment(amount, installment);

        String effectiveRef = (reference != null && !reference.isBlank())
                ? reference.trim()
                : "CASH-" + loan.id + "-" + installment.id + "-" + System.currentTimeMillis();

        if (findExistingPaymentByMethodAndReference("CASH", effectiveRef) != null) {
            throw new IllegalStateException("Ya existe un pago en efectivo con esa referencia: " + effectiveRef);
        }

        Payment payment = new Payment();
        payment.loan = loan;
        payment.registeredBy = currentUser;
        payment.paidAt = LocalDate.now();
        payment.amount = amount;
        payment.method = "CASH";
        payment.reference = effectiveRef;

        Payment savedPayment = paymentRepository.save(payment);
        applyAllocationAndUpdateBalances(savedPayment, installment, loan, amount);
        return savedPayment;
    }

    @Transactional
    public Payment registerTransferPayment(
            Long installmentId,
            BigDecimal amountInput,
            String operationCode,
            MultipartFile receiptFile,
            AppUser currentUser) {
        Installment installment = installmentRepository.findById(installmentId)
                .orElseThrow(() -> new IllegalArgumentException("Cuota no encontrada"));
        Loan loan = loanRepository.findById(installment.loan.id)
                .orElseThrow(() -> new IllegalArgumentException("Préstamo no encontrado"));

        validateAdvisorAndAgency(currentUser, loan);
        BigDecimal amount = normalizeAndValidatePositiveAmount(amountInput);
        validateAmountAgainstInstallment(amount, installment);

        if (operationCode == null || operationCode.isBlank()) {
            throw new IllegalArgumentException("El código de operación es obligatorio para transferencias");
        }
        String normalizedRef = operationCode.trim();
        if (findExistingPaymentByMethodAndReference("TRANSFER", normalizedRef) != null) {
            throw new IllegalStateException("Ya existe un pago registrado con el código de operación: " + normalizedRef);
        }

        validateReceiptFile(receiptFile);
        String storagePath = uploadReceiptToSupabase(loan.id, installment.id, receiptFile);

        Payment payment = new Payment();
        payment.loan = loan;
        payment.registeredBy = currentUser;
        payment.paidAt = LocalDate.now();
        payment.amount = amount;
        payment.method = "TRANSFER";
        payment.reference = normalizedRef;
        payment.receiptImageData = storagePath;

        Payment savedPayment = paymentRepository.save(payment);
        applyAllocationAndUpdateBalances(savedPayment, installment, loan, amount);
        return savedPayment;
    }

    @Transactional(readOnly = true)
    public List<Payment> getLoanPaymentsHistory(Long loanId) {
        if (!loanRepository.existsById(loanId)) {
            throw new IllegalArgumentException("Préstamo no encontrado: " + loanId);
        }
        return paymentRepository.findByLoanIdOrderByPaidAtDesc(loanId);
    }

    private Payment findExistingPaymentByMethodAndReference(String method, String reference) {
        if (reference == null || reference.isBlank()) {
            return null;
        }
        return paymentRepository.findAll().stream()
                .filter(p -> method.equalsIgnoreCase(p.method) && reference.equalsIgnoreCase(p.reference))
                .findFirst()
                .orElse(null);
    }

    private void validateAdvisorAndAgency(AppUser user, Loan loan) {
        if (user == null) {
            throw new SecurityException("Usuario no autenticado");
        }
        Long userAgencyId = user.agency != null ? user.agency.id : null;
        Long loanAgencyId = loan.agency != null ? loan.agency.id : null;
        if (userAgencyId != null && loanAgencyId != null && !userAgencyId.equals(loanAgencyId)) {
            throw new SecurityException("El préstamo no pertenece a la sucursal del asesor");
        }
    }

    private BigDecimal normalizeAndValidatePositiveAmount(BigDecimal amountInput) {
        if (amountInput == null || amountInput.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("El importe del pago debe ser mayor que cero");
        }
        return amountInput.setScale(2, RoundingMode.HALF_UP);
    }

    private void validateAmountAgainstInstallment(BigDecimal amount, Installment installment) {
        BigDecimal outstanding = installment.outstanding().setScale(2, RoundingMode.HALF_UP);
        if (outstanding.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("La cuota ya no tiene saldo pendiente");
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
        if (contentType == null || !ALLOWED_RECEIPT_TYPES.contains(contentType.toLowerCase())) {
            throw new IllegalArgumentException("Formato de comprobante no permitido. Use JPG, PNG, WEBP o PDF");
        }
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

        installment.insurancePaid = insPaid.add(insuranceAlloc);
        installment.interestPaid = intPaid.add(interestAlloc);
        installment.principalPaid = priPaid.add(principalAlloc);

        if (installment.outstanding().compareTo(BigDecimal.ZERO) == 0) {
            installment.status = "PAGADA";
        }
        installmentRepository.save(installment);

        // Actualizar capital pendiente del préstamo únicamente por el capital amortizado
        if (principalAlloc.compareTo(BigDecimal.ZERO) > 0 && loan.outstandingPrincipal != null) {
            loan.outstandingPrincipal = loan.outstandingPrincipal.subtract(principalAlloc).max(BigDecimal.ZERO);
            loanRepository.save(loan);
        }

        PaymentAllocation allocation = new PaymentAllocation();
        allocation.payment = payment;
        allocation.installment = installment;
        allocation.principalAmount = principalAlloc;
        allocation.interestAmount = interestAlloc;
        allocation.insuranceAmount = insuranceAlloc;
        allocationRepository.save(allocation);
    }
}