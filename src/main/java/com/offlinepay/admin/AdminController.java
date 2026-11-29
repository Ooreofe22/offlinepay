package com.offlinepay.admin;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.ledger.LedgerEntry;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.model.UserStatus;
import com.offlinepay.offline.model.*;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.offline.repository.OfflinePaymentRepository;
import com.offlinepay.offline.repository.SecurityEventRepository;
import com.offlinepay.offline.service.Money;
import com.offlinepay.offline.service.OfflineWalletService;
import com.offlinepay.offline.service.ReleaseService;
import com.offlinepay.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/**
 * Bank back-office API used by the admin portal (/portal/).
 * Reads go straight to the repositories (reporting); changes to devices or money go through
 * the offline and ledger services, which own those rules.
 * Every request must carry the X-Admin-Key header; AdminKeyFilter checks it before
 * any method here runs. Every change is written to the admin audit log (AdminAction).
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final UserRepository userRepository;
    private final DeviceRepository deviceRepository;
    private final OfflinePaymentRepository paymentRepository;
    private final SecurityEventRepository eventRepository;
    private final AdminActionRepository auditLog;
    private final LedgerService ledger;
    private final OfflineWalletService walletService;
    private final ReleaseService releaseService;

    public AdminController(UserRepository userRepository, DeviceRepository deviceRepository,
                           OfflinePaymentRepository paymentRepository, SecurityEventRepository eventRepository,
                           AdminActionRepository auditLog, LedgerService ledger, OfflineWalletService walletService,
                           ReleaseService releaseService) {
        this.walletService = walletService;
        this.releaseService = releaseService;
        this.userRepository = userRepository;
        this.deviceRepository = deviceRepository;
        this.paymentRepository = paymentRepository;
        this.eventRepository = eventRepository;
        this.auditLog = auditLog;
        this.ledger = ledger;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Long> attacks = new LinkedHashMap<>();
        Arrays.stream(SecurityEventType.values()).forEach(t -> attacks.put(t.name(), eventRepository.countByType(t)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("users", userRepository.count());
        body.put("devices", deviceRepository.count());
        body.put("frozenDevices", deviceRepository.countByStatus(DeviceStatus.FROZEN));
        body.put("settledPayments", paymentRepository.countByStatus(PaymentStatus.SETTLED));
        body.put("paymentsOnHold", paymentRepository.countByStatus(PaymentStatus.ON_HOLD));
        body.put("accountsUnderReview", userRepository.countByUnderReviewTrue());
        body.put("settledVolume", Money.toNaira(paymentRepository.totalVolumeKobo()));
        body.put("doubleSpends", paymentRepository.countByFraudFlag(FraudFlag.DOUBLE_SPEND));
        body.put("overspends", paymentRepository.countByFraudFlag(FraudFlag.OVERSPEND));
        body.put("securityEventsByType", attacks);
        return body;
    }

    // ---- accounts ----

    @GetMapping("/accounts")
    public List<AccountView> accounts() {
        return userRepository.findAllByOrderByCreatedAtDesc().stream().map(AccountView::from).toList();
    }

    /** One account with its devices, payments and the security events tied to it. */
    @GetMapping("/accounts/{id}")
    @Transactional(readOnly = true)
    public Map<String, Object> account(@PathVariable String id) {
        User user = findUser(id);
        List<Device> devices = deviceRepository.findByUserIdOrderByCreatedAtDesc(id);
        List<Long> deviceIds = devices.stream().map(Device::getId).toList();

        // Events this user submitted, plus events about payments signed by their devices
        Map<Long, SecurityEvent> events = new TreeMap<>(Comparator.reverseOrder());
        eventRepository.findBySubmittedByUserIdOrderByCreatedAtDesc(id).forEach(e -> events.put(e.getId(), e));
        if (!deviceIds.isEmpty()) {
            eventRepository.findByPayerDeviceIdInOrderByCreatedAtDesc(deviceIds).forEach(e -> events.put(e.getId(), e));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account", AccountView.from(user));
        body.put("devices", devices.stream().map(DeviceView::from).toList());
        body.put("payments", paymentRepository.findByPayerUserIdOrReceiverUserIdOrderBySettledAtDesc(id, id).stream()
                .map(PaymentView::from).toList());
        body.put("securityEvents", events.values());
        body.put("statement", ledger.statement(id).stream().map(StatementLine::from).toList());
        return body;
    }

    @PostMapping("/accounts/{id}/suspend")
    @Transactional
    public Map<String, String> suspend(@PathVariable String id, HttpServletRequest request) {
        return setStatus(id, UserStatus.SUSPENDED, "SUSPEND_ACCOUNT", request);
    }

    @PostMapping("/accounts/{id}/reactivate")
    @Transactional
    public Map<String, String> reactivate(@PathVariable String id, HttpServletRequest request) {
        return setStatus(id, UserStatus.ACTIVE, "REACTIVATE_ACCOUNT", request);
    }

    private Map<String, String> setStatus(String id, UserStatus status, String action, HttpServletRequest request) {
        User user = findUser(id);
        user.setStatus(status);
        user.setUpdatedAt(Instant.now());
        userRepository.save(user);
        audit(action, "ACCOUNT", id, user.getEmail(), request);
        return Map.of("id", id, "status", status.name());
    }

    // ---- devices ----

    @GetMapping("/devices")
    @Transactional(readOnly = true)
    public List<DeviceView> devices() {
        return deviceRepository.findAllByOrderByCreatedAtDesc().stream().map(DeviceView::from).toList();
    }

    /**
     * Freeze a device by hand and revoke its certificates (B2). Body: {reason?, reportedStolen?}.
     * reportedStolen = the owner called the bank about a theft; the bank then refunds the owner
     * for payments signed after now (DESIGN_DECISIONS.md section 1).
     */
    @PostMapping("/devices/{id}/freeze")
    @Transactional
    public Map<String, String> freeze(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                      HttpServletRequest request) {
        Object given = body == null ? null : body.get("reason");
        String reason = given == null || given.toString().isBlank() ? "no reason given" : given.toString().trim();
        if (reason.length() > 120) reason = reason.substring(0, 120);
        boolean reportedStolen = body != null && Boolean.TRUE.equals(body.get("reportedStolen"));
        walletService.freezeDevice(id, "Frozen by the bank: " + reason, reportedStolen);
        audit(reportedStolen ? "FREEZE_DEVICE_STOLEN" : "FREEZE_DEVICE", "DEVICE", String.valueOf(id), reason, request);
        return Map.of("deviceId", String.valueOf(id), "status", "FROZEN");
    }

    /** Lift a freeze after review (e.g. the double-spend was a genuine app bug). */
    @PostMapping("/devices/{id}/unfreeze")
    @Transactional
    public Map<String, String> unfreeze(@PathVariable Long id, HttpServletRequest request) {
        String previousReason = deviceRepository.findById(id).map(Device::getFrozenReason).orElse(null);
        walletService.unfreezeDevice(id);
        audit("UNFREEZE_DEVICE", "DEVICE", String.valueOf(id), previousReason, request);
        return Map.of("deviceId", String.valueOf(id), "status", "ACTIVE");
    }

    /** B3: the bank has reviewed an account flagged for receiving from frozen devices; its held money can be released. */
    @PostMapping("/accounts/{id}/clear-review")
    @Transactional
    public Map<String, String> clearReview(@PathVariable String id, HttpServletRequest request) {
        User u = releaseService.clearReview(id);
        audit("CLEAR_REVIEW", "ACCOUNT", id, u.getEmail(), request);
        return Map.of("id", id, "underReview", "false");
    }

    // ---- payments and the security log ----

    @GetMapping("/payments")
    public List<PaymentView> payments() {
        return paymentRepository.findAllByOrderByIdDesc().stream().map(PaymentView::from).toList();
    }

    @GetMapping("/payments/flagged")
    public List<PaymentView> flagged() {
        return paymentRepository.findByFraudFlagNotOrderBySettledAtDesc(FraudFlag.NONE).stream()
                .map(PaymentView::from).toList();
    }

    /** Everything recorded about one payment, including the raw signed token. */
    @GetMapping("/payments/{paymentId}")
    public PaymentDetail payment(@PathVariable String paymentId) {
        return paymentRepository.findByPaymentId(paymentId).map(PaymentDetail::from)
                .orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_NOT_FOUND, "Payment not found"));
    }

    @GetMapping("/security-events")
    public List<SecurityEvent> securityEvents() {
        return eventRepository.findAllByOrderByCreatedAtDesc();
    }

    // ---- the books and the audit trail ----

    /** Checks every stored balance against the double-entry ledger. "balanced": true means the books add up. */
    @GetMapping("/reconciliation")
    public LedgerService.Reconciliation reconciliation() {
        return ledger.reconcile();
    }

    @GetMapping("/audit-log")
    public List<AdminAction> auditLog() {
        return auditLog.findAllByOrderByIdDesc();
    }

    private void audit(String action, String targetType, String targetId, String detail, HttpServletRequest request) {
        AdminAction a = new AdminAction();
        a.setAction(action);
        a.setTargetType(targetType);
        a.setTargetId(targetId);
        a.setDetail(truncate(detail, 200));
        // The real caller's address: behind Railway's proxy, Tomcat fills it from X-Forwarded-For
        // (prod profile: server.forward-headers-strategy=native), trusting only the proxy's own header
        a.setIpAddress(truncate(request.getRemoteAddr(), 64));
        a.setUserAgent(truncate(request.getHeader("User-Agent"), 200));
        auditLog.save(a);
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private User findUser(String id) {
        return userRepository.findById(id).orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "Account not found"));
    }



    // ---- response shapes ----

    public record AccountView(String id, String email, String displayName, BigDecimal balance, BigDecimal held,
                              String status, boolean underReview, String reviewReason, Instant lastSyncAt, Instant createdAt) {
        static AccountView from(User u) {
            return new AccountView(u.getId(), u.getEmail(), u.getDisplayName(), Money.toNaira(u.getBalanceKobo()),
                    Money.toNaira(u.getHeldKobo()), u.getStatus().name(), u.isUnderReview(), u.getReviewReason(),
                    u.getLastSyncAt(), u.getCreatedAt());
        }
    }

    public record DeviceView(String deviceId, String userId, String userEmail, String displayName, String label,
                             String status, String hardwareLevel, BigDecimal offlineReserved, long highestCounterSeen,
                             String frozenReason, Instant frozenAt, Instant certificateExpiresAt, Instant createdAt) {
        static DeviceView from(Device d) {
            return new DeviceView(String.valueOf(d.getId()), d.getUser().getId(), d.getUser().getEmail(),
                    d.getUser().getDisplayName(), d.getLabel(), d.getStatus().name(), d.getHardwareLevel().name(),
                    Money.toNaira(d.getReservedKobo()), d.getHighestCounterSeen(), d.getFrozenReason(),
                    d.getFrozenAt(), d.getCertificateExpiresAt(), d.getCreatedAt());
        }
    }

    public record PaymentView(String paymentId, String payer, String receiver, BigDecimal amount, long counter,
                              String status, String fraudFlag, BigDecimal recoveredFromMain, BigDecimal bankAbsorbed,
                              Instant signedAt, Instant settledAt) {
        static PaymentView from(OfflinePayment p) {
            return new PaymentView(p.getPaymentId(), p.getPayerName(), p.getReceiverName(),
                    Money.toNaira(p.getAmountKobo()), p.getCounter(), p.getStatus().name(), p.getFraudFlag().name(),
                    Money.toNaira(p.getRecoveredFromMainKobo()), Money.toNaira(p.getBankAbsorbedKobo()),
                    p.getSignedAt(), p.getSettledAt());
        }
    }

    public record StatementLine(String transactionId, String account, String deviceId, String type, BigDecimal amount,
                                BigDecimal balanceAfter, String reference, Instant createdAt) {
        static StatementLine from(LedgerEntry e) {
            return new StatementLine(e.getTransactionId(), e.getAccount().name(),
                    e.getDeviceId() == null ? null : String.valueOf(e.getDeviceId()), e.getType().name(),
                    Money.toNaira(e.getAmountKobo()),
                    e.getBalanceAfterKobo() == null ? null : Money.toNaira(e.getBalanceAfterKobo()),
                    e.getReference(), e.getCreatedAt());
        }
    }

    public record PaymentDetail(String paymentId, String payer, String payerUserId, String payerDeviceId,
                                String receiver, String receiverUserId, String receiverDeviceId, BigDecimal amount,
                                long counter, String nonce, String certificateSerial, String status, String fraudFlag,
                                BigDecimal recoveredFromMain, BigDecimal bankAbsorbed, Instant creditHeldUntil,
                                String submittedByUserId, Instant signedAt, Instant settledAt, Instant releasedAt,
                                String rawToken) {
        static PaymentDetail from(OfflinePayment p) {
            // 64-bit IDs go out as strings: JavaScript numbers lose precision above 2^53
            return new PaymentDetail(p.getPaymentId(), p.getPayerName(), p.getPayerUserId(),
                    String.valueOf(p.getPayerDeviceId()), p.getReceiverName(), p.getReceiverUserId(),
                    String.valueOf(p.getReceiverDeviceId()), Money.toNaira(p.getAmountKobo()), p.getCounter(),
                    String.valueOf(p.getNonce()), String.valueOf(p.getCertificateSerial()), p.getStatus().name(),
                    p.getFraudFlag().name(), Money.toNaira(p.getRecoveredFromMainKobo()), Money.toNaira(p.getBankAbsorbedKobo()),
                    p.getReceiverCreditHeldUntil(), p.getSubmittedByUserId(), p.getSignedAt(), p.getSettledAt(),
                    p.getReleasedAt(), p.getRawToken());
        }
    }
}
