package pe.financiera.prestamos;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

record PaymentHistoryItem(
        Long id,
        LocalDate paidAt,
        BigDecimal amount,
        BigDecimal cashRoundingAdjustment,
        String method,
        Long installmentId,
        Integer installmentNumber,
        String reference,
        String status,
        String receipt,
        BigDecimal principalAmount,
        BigDecimal interestAmount,
        BigDecimal insuranceAmount,
        BigDecimal lateFeeAmount
) {}

record PaymentApiError(String error) {}

@RestController
@RequestMapping("/api")
public class PaymentController {

    private final PaymentService paymentService;
    private final UserRepository userRepository;

    public PaymentController(PaymentService paymentService, UserRepository userRepository) {
        this.paymentService = paymentService;
        this.userRepository = userRepository;
    }

    public record CashPaymentRequest(
            Long installmentId,
            BigDecimal amount,
            String reference,
            Boolean fullPayment
    ) {}

    @PostMapping(value = "/payments", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Payment> createCashPayment(
            @RequestBody CashPaymentRequest request,
            Authentication authentication) {
        AppUser currentUser = resolveCurrentUser(authentication);
        Payment saved = paymentService.registerCashPayment(
                request.installmentId(),
                request.amount(),
                request.reference(),
                currentUser, request.fullPayment()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    @PostMapping(value = "/payments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Payment> createTransferPayment(
            @RequestParam("installmentId") Long installmentId,
            @RequestParam("amount") BigDecimal amount,
            @RequestParam("referenceCode") String referenceCode,
            @RequestPart("receipt") MultipartFile receipt,
            Authentication authentication) {
        AppUser currentUser = resolveCurrentUser(authentication);
        Payment saved = paymentService.registerTransferPayment(
                installmentId,
                amount,
                referenceCode,
                receipt,
                currentUser
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    @GetMapping("/loans/{id}/payments")
    public ResponseEntity<List<PaymentHistoryItem>> getLoanPayments(@PathVariable("id") Long loanId,
            Authentication authentication) {
        AppUser actor = resolveCurrentUser(authentication);
        return ResponseEntity.ok(paymentService.getLoanPaymentsHistory(loanId, actor));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<PaymentApiError> forbidden(AccessDeniedException exception) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new PaymentApiError(exception.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<PaymentApiError> invalidRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(new PaymentApiError(exception.getMessage()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<PaymentApiError> duplicatePayment(DataIntegrityViolationException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new PaymentApiError("El pago ya fue registrado o existe un conflicto de integridad."));
    }

    @ExceptionHandler(PaymentConflictException.class)
    ResponseEntity<PaymentApiError> paymentConflict(PaymentConflictException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new PaymentApiError(exception.getMessage()));
    }

    private AppUser resolveCurrentUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof AppUser user) {
            return user;
        }
        String username = principal instanceof UserDetails userDetails
                ? userDetails.getUsername()
                : authentication.getName();
        return userRepository.findByUsername(username).orElse(null);
    }
}
