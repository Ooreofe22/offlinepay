package com.offlinepay.offline.web;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.idempotency.IdempotencyService;
import com.offlinepay.model.User;
import com.offlinepay.offline.model.Device;
import com.offlinepay.offline.model.OfflinePayment;
import com.offlinepay.offline.protocol.PayerCertificate;
import com.offlinepay.offline.service.*;
import com.offlinepay.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/offline")
public class OfflineController {

    private final OfflineWalletService walletService;
    private final SettlementService settlementService;
    private final SyncService syncService;
    private final BankKeyService bankKeyService;
    private final UserRepository userRepository;
    private final IdempotencyService idempotency;

    public OfflineController(OfflineWalletService walletService, SettlementService settlementService,
                             SyncService syncService, BankKeyService bankKeyService, UserRepository userRepository,
                             IdempotencyService idempotency) {
        this.walletService = walletService;
        this.settlementService = settlementService;
        this.syncService = syncService;
        this.bankKeyService = bankKeyService;
        this.userRepository = userRepository;
        this.idempotency = idempotency;
    }

    /** Public: the key every phone needs to check certificates offline. Ship it inside the app. */
    @GetMapping("/bank-public-key")
    public Map<String, Object> bankPublicKey() {
        return Map.of(
                "algorithm", "ECDSA P-256 (secp256r1), SHA256withECDSA",
                "publicKeyRaw", bankKeyService.publicKeyRawBase64(),
                "publicKeyX509", bankKeyService.publicKeyX509Base64());
    }

    /**
     * B4: the challenge the phone puts into its key attestation (Android: setAttestationChallenge)
     * when it creates its key. Valid for 10 minutes, for this account only.
     */
    @GetMapping("/devices/attestation-challenge")
    public Map<String, String> attestationChallenge(Authentication auth) {
        return Map.of("challenge", walletService.attestationChallenge(userId(auth)));
    }

    /** Registers this phone's hardware-backed public key, with its key attestation (B4). */
    @PostMapping("/devices")
    public ResponseEntity<?> registerDevice(@RequestBody RegisterDeviceRequest request, Authentication auth) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(request.publicKey());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ApiException(ErrorCode.INVALID_PUBLIC_KEY, "publicKey must be standard base64");
        }
        Device device = walletService.registerDevice(userId(auth), key, request.label(), request.attestation());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "deviceId", String.valueOf(device.getId()),
                "status", device.getStatus().name(),
                "hardwareLevel", device.getHardwareLevel().name(),
                "walletLimit", Money.toNaira(walletService.limitFor(device))));
    }

    /**
     * B2: the owner freezes their own lost or stolen phone (e.g. logged in on a new phone).
     * Its certificates are revoked; sellers learn about it at their next sync.
     */
    @PostMapping("/devices/{deviceId}/freeze")
    public Map<String, String> freezeOwnDevice(@PathVariable long deviceId, Authentication auth) {
        Device d = walletService.freezeOwnDevice(userId(auth), deviceId);
        return Map.of("deviceId", String.valueOf(d.getId()), "status", d.getStatus().name());
    }

    /** Main balance, held money, offline wallet and current certificate in one call - the Home screen. */
    @GetMapping("/wallet")
    public WalletView wallet(Authentication auth) {
        String id = userId(auth);
        User user = userRepository.findById(id).orElseThrow();
        Device device = walletService.currentDevice(id);
        return WalletView.of(user.getBalanceKobo(), user.getHeldKobo(), device, null, walletService.limitFor(device));
    }

    /**
     * Send a fresh Idempotency-Key (e.g. a UUID) with every load and unload, and the SAME key
     * when retrying after a network error. A retry then returns the first answer instead of
     * moving the money twice.
     */
    @PostMapping("/wallet/load")
    public WalletView load(@RequestBody AmountRequest request, Authentication auth,
                           @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        String id = userId(auth);
        return idempotency.run(id, idempotencyKey, "wallet.load", fingerprint(request), WalletView.class, () -> {
            var r = walletService.load(id, request.amount());
            return WalletView.of(r.mainBalanceKobo(), r.heldKobo(), r.device(), r.certificate(), walletService.limitFor(r.device()));
        });
    }

    @PostMapping("/wallet/unload")
    public WalletView unload(@RequestBody AmountRequest request, Authentication auth,
                             @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        String id = userId(auth);
        return idempotency.run(id, idempotencyKey, "wallet.unload", fingerprint(request), WalletView.class, () -> {
            var r = walletService.unload(id, request.amount());
            return WalletView.of(r.mainBalanceKobo(), r.heldKobo(), r.device(), r.certificate(), walletService.limitFor(r.device()));
        });
    }

    private static String fingerprint(AmountRequest request) {
        return "amount=" + (request.amount() == null ? "null" : request.amount().stripTrailingZeros().toPlainString());
    }

    @PostMapping("/wallet/certificate")
    public Map<String, Object> renewCertificate(Authentication auth) {
        PayerCertificate cert = walletService.renewCertificate(userId(auth));
        return Map.of(
                "certificate", cert.toBase64Url(),
                "expiresAt", Instant.ofEpochSecond(cert.expiresAt()).toString(),
                "limit", Money.toNaira(cert.limitKobo()));
    }

    /**
     * Uploads tokens collected offline and fetches the revocation list.
     *   tokens:      payments received, and payments made that the seller confirmed -> settled
     *   unconfirmed: payments this phone signed but the seller never confirmed -> held for the seller
     *                to claim until the deadline, then returned (C)
     * Both may be empty: a sync with nothing to upload still returns the revocation list (B2),
     * which the phone must store and check before accepting any payment.
     */
    @PostMapping("/sync")
    public Map<String, Object> sync(@RequestBody SyncRequest request, Authentication auth) {
        var r = syncService.sync(userId(auth), request.tokens(), request.unconfirmed());
        var all = new java.util.ArrayList<>(r.results());
        all.addAll(r.unconfirmedResults());
        return Map.of(
                "settled", all.stream().filter(x -> x.status() == SettlementResult.Status.SETTLED).count(),
                "onHold", all.stream().filter(x -> x.status() == SettlementResult.Status.ON_HOLD).count(),
                "rejected", all.stream().filter(x -> x.status() == SettlementResult.Status.REJECTED).count(),
                "results", r.results(),
                "unconfirmedResults", r.unconfirmedResults(),
                "releasedToYou", r.releasedToYou(),
                "revokedCertificates", r.revokedCertificates(),
                "syncedAt", r.syncedAt().toString());
    }

    @GetMapping("/payments")
    public List<PaymentView> payments(Authentication auth) {
        String id = userId(auth);
        return settlementService.paymentsFor(id).stream().map(p -> PaymentView.from(p, id)).toList();
    }

    private static String userId(Authentication auth) {
        return ((User) auth.getPrincipal()).getId();
    }

    // ---- request / response bodies ----

    public record RegisterDeviceRequest(String publicKey, String label, AttestationService.Evidence attestation) {}

    public record AmountRequest(BigDecimal amount) {}

    public record SyncRequest(List<String> tokens, List<String> unconfirmed) {}

    /** heldBalance: money from flagged payments the bank holds for 48 hours; it can't be loaded or spent yet (B3). */
    public record WalletView(BigDecimal mainBalance, BigDecimal heldBalance, String deviceId, String deviceStatus,
                             String frozenReason, String hardwareLevel, BigDecimal offlineReserved, BigDecimal offlineLimit,
                             String certificate, String certificateExpiresAt) {
        static WalletView of(long mainKobo, long heldKobo, Device d, PayerCertificate cert, long limitKobo) {
            return new WalletView(Money.toNaira(mainKobo), Money.toNaira(heldKobo), String.valueOf(d.getId()),
                    d.getStatus().name(), d.getFrozenReason(), d.getHardwareLevel().name(),
                    Money.toNaira(d.getReservedKobo()), Money.toNaira(limitKobo),
                    cert == null ? null : cert.toBase64Url(),
                    d.getCertificateExpiresAt() == null ? null : d.getCertificateExpiresAt().toString());
        }
    }

    public record PaymentView(String paymentId, String direction, String status, BigDecimal amount, String counterparty,
                              long counter, String fraudFlag, String signedAt, String settledAt) {
        static PaymentView from(OfflinePayment p, String me) {
            boolean outgoing = me.equals(p.getPayerUserId());
            return new PaymentView(p.getPaymentId(), outgoing ? "SENT" : "RECEIVED", p.getStatus().name(),
                    Money.toNaira(p.getAmountKobo()), outgoing ? p.getReceiverName() : p.getPayerName(), p.getCounter(),
                    p.getFraudFlag().name(), p.getSignedAt().toString(),
                    p.getSettledAt() == null ? null : p.getSettledAt().toString());
        }
    }
}
