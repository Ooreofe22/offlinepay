package com.offlinepay.admin;

import com.offlinepay.model.User;
import com.offlinepay.model.UserStatus;
import com.offlinepay.offline.model.*;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.offline.repository.OfflinePaymentRepository;
import com.offlinepay.offline.repository.SecurityEventRepository;
import com.offlinepay.offline.service.Money;
import com.offlinepay.repository.UserRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/**
 * Bank back-office API used by the admin portal (/portal/).
 * Every request must carry the X-Admin-Key header; AdminKeyFilter checks it before
 * any method here runs.
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final UserRepository userRepository;
    private final DeviceRepository deviceRepository;
    private final OfflinePaymentRepository paymentRepository;
    private final SecurityEventRepository eventRepository;

    public AdminController(UserRepository userRepository, DeviceRepository deviceRepository,
                           OfflinePaymentRepository paymentRepository, SecurityEventRepository eventRepository) {
        this.userRepository = userRepository;
        this.deviceRepository = deviceRepository;
        this.paymentRepository = paymentRepository;
        this.eventRepository = eventRepository;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Long> attacks = new LinkedHashMap<>();
        Arrays.stream(SecurityEventType.values()).forEach(t -> attacks.put(t.name(), eventRepository.countByType(t)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("users", userRepository.count());
        body.put("devices", deviceRepository.count());
        body.put("frozenDevices", deviceRepository.countByStatus(DeviceStatus.FROZEN));
        body.put("settledPayments", paymentRepository.count());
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
        User user = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Account not found"));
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
        return body;
    }

    @PostMapping("/accounts/{id}/suspend")
    public Map<String, String> suspend(@PathVariable String id) {
        return setStatus(id, UserStatus.SUSPENDED);
    }

    @PostMapping("/accounts/{id}/reactivate")
    public Map<String, String> reactivate(@PathVariable String id) {
        return setStatus(id, UserStatus.ACTIVE);
    }

    private Map<String, String> setStatus(String id, UserStatus status) {
        User user = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Account not found"));
        user.setStatus(status);
        user.setUpdatedAt(Instant.now());
        userRepository.save(user);
        return Map.of("id", id, "status", status.name());
    }

    // ---- devices ----

    @GetMapping("/devices")
    @Transactional(readOnly = true)
    public List<DeviceView> devices() {
        return deviceRepository.findAllByOrderByCreatedAtDesc().stream().map(DeviceView::from).toList();
    }

    /**
     * Freeze a device by hand, e.g. the owner reports the phone stolen. A frozen device
     * cannot load money or get a new certificate. Payments it already signed still settle
     * for their receivers (the bank guarantee).
     */
    @PostMapping("/devices/{id}/freeze")
    @Transactional
    public Map<String, String> freeze(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        Device d = deviceRepository.findByIdForUpdate(id).orElseThrow(() -> new IllegalArgumentException("Device not found"));
        if (d.getStatus() != DeviceStatus.ACTIVE) throw new IllegalStateException("Only an active device can be frozen");
        String reason = body == null ? null : body.get("reason");
        d.setStatus(DeviceStatus.FROZEN);
        d.setFrozenReason("Frozen by the bank: " + (reason == null || reason.isBlank() ? "no reason given" : reason.trim()));
        d.setFrozenAt(Instant.now());
        d.setUpdatedAt(Instant.now());
        deviceRepository.save(d);
        return Map.of("deviceId", String.valueOf(id), "status", "FROZEN");
    }

    /** Lift a freeze after review (e.g. the double-spend was a genuine app bug). */
    @PostMapping("/devices/{id}/unfreeze")
    @Transactional
    public Map<String, String> unfreeze(@PathVariable Long id) {
        Device d = deviceRepository.findByIdForUpdate(id).orElseThrow(() -> new IllegalArgumentException("Device not found"));
        if (d.getStatus() != DeviceStatus.FROZEN) throw new IllegalStateException("Device is not frozen");
        d.setStatus(DeviceStatus.ACTIVE);
        d.setFrozenReason(null);
        d.setFrozenAt(null);
        d.setUpdatedAt(Instant.now());
        deviceRepository.save(d);
        return Map.of("deviceId", String.valueOf(id), "status", "ACTIVE");
    }

    // ---- payments and the security log ----

    @GetMapping("/payments")
    public List<PaymentView> payments() {
        return paymentRepository.findAllByOrderBySettledAtDesc().stream().map(PaymentView::from).toList();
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
                .orElseThrow(() -> new IllegalArgumentException("Payment not found"));
    }

    @GetMapping("/security-events")
    public List<SecurityEvent> securityEvents() {
        return eventRepository.findAllByOrderByCreatedAtDesc();
    }

    // ---- response shapes ----

    public record AccountView(String id, String email, String displayName, BigDecimal balance, String status,
                              Instant createdAt) {
        static AccountView from(User u) {
            return new AccountView(u.getId(), u.getEmail(), u.getDisplayName(), u.getBalance(), u.getStatus().name(),
                    u.getCreatedAt());
        }
    }

    public record DeviceView(String deviceId, String userId, String userEmail, String displayName, String label,
                             String status, BigDecimal offlineReserved, long highestCounterSeen, String frozenReason,
                             Instant frozenAt, Instant certificateExpiresAt, Instant createdAt) {
        static DeviceView from(Device d) {
            return new DeviceView(String.valueOf(d.getId()), d.getUser().getId(), d.getUser().getEmail(),
                    d.getUser().getDisplayName(), d.getLabel(), d.getStatus().name(),
                    Money.toNaira(d.getReservedKobo()), d.getHighestCounterSeen(), d.getFrozenReason(),
                    d.getFrozenAt(), d.getCertificateExpiresAt(), d.getCreatedAt());
        }
    }

    public record PaymentView(String paymentId, String payer, String receiver, BigDecimal amount, long counter,
                              String fraudFlag, BigDecimal recoveredFromMain, Instant signedAt, Instant settledAt) {
        static PaymentView from(OfflinePayment p) {
            return new PaymentView(p.getPaymentId(), p.getPayerName(), p.getReceiverName(),
                    Money.toNaira(p.getAmountKobo()), p.getCounter(), p.getFraudFlag().name(),
                    Money.toNaira(p.getRecoveredFromMainKobo()), p.getSignedAt(), p.getSettledAt());
        }
    }

    public record PaymentDetail(String paymentId, String payer, String payerUserId, String payerDeviceId,
                                String receiver, String receiverUserId, String receiverDeviceId, BigDecimal amount,
                                long counter, String nonce, String certificateSerial, String fraudFlag,
                                BigDecimal recoveredFromMain, String submittedByUserId, Instant signedAt,
                                Instant settledAt, String rawToken) {
        static PaymentDetail from(OfflinePayment p) {
            // 64-bit IDs go out as strings: JavaScript numbers lose precision above 2^53
            return new PaymentDetail(p.getPaymentId(), p.getPayerName(), p.getPayerUserId(),
                    String.valueOf(p.getPayerDeviceId()), p.getReceiverName(), p.getReceiverUserId(),
                    String.valueOf(p.getReceiverDeviceId()), Money.toNaira(p.getAmountKobo()), p.getCounter(),
                    String.valueOf(p.getNonce()), String.valueOf(p.getCertificateSerial()), p.getFraudFlag().name(),
                    Money.toNaira(p.getRecoveredFromMainKobo()), p.getSubmittedByUserId(), p.getSignedAt(),
                    p.getSettledAt(), p.getRawToken());
        }
    }
}
