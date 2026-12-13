package pe.financiera.prestamos;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.util.List;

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
            String reference
    ) {}

    @PostMapping(value = "/payments", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Payment> createCashPayment(
            @RequestBody CashPaymentRequest request,
            @AuthenticationPrincipal Object principal) {
        AppUser currentUser = resolveCurrentUser(principal);
        Payment saved = paymentService.registerCashPayment(
                request.installmentId(),
                request.amount(),
                request.reference(),
                currentUser
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    @PostMapping(value = "/payments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Payment> createTransferPayment(
            @RequestParam("installmentId") Long installmentId,
            @RequestParam("amount") BigDecimal amount,
            @RequestParam("referenceCode") String referenceCode,
            @RequestPart("receipt") MultipartFile receipt,
            @AuthenticationPrincipal Object principal) {
        AppUser currentUser = resolveCurrentUser(principal);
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
    public ResponseEntity<List<Payment>> getLoanPayments(@PathVariable("id") Long loanId) {
        return ResponseEntity.ok(paymentService.getLoanPaymentsHistory(loanId));
    }

    private AppUser resolveCurrentUser(Object principal) {
        if (principal instanceof AppUser user) {
            return user;
        }
        if (principal != null) {
            String username = principal.toString();
            return userRepository.findByUsername(username).orElse(null);
        }
        return null;
    }
}