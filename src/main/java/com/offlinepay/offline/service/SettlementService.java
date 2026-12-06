package com.offlinepay.offline.service;

import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.offline.model.*;
import com.offlinepay.offline.protocol.PayerCertificate;
import com.offlinepay.offline.protocol.PaymentToken;
import com.offlinepay.offline.protocol.ProtocolException;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.offline.repository.OfflinePaymentRepository;
import com.offlinepay.offline.repository.RevocationRepository;
import com.offlinepay.offline.repository.SecurityEventRepository;
import com.offlinepay.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Turns offline payment tokens into real ledger movements once a phone is back online.
 *
 * For every token, in order:
 *   1. Parse it                                    -> MALFORMED_TOKEN
 *   2. Bank signature on the certificate           -> FORGED_CERTIFICATE
 *   3. Certificate belongs to the claimed payer    -> CERTIFICATE_DEVICE_MISMATCH
 *   4. Payer signature on the token                -> TAMPERED_TOKEN
 *   5. Payer and receiver devices exist            -> UNKNOWN_DEVICE
 *   6. Certificate key matches the registered key  -> KEY_MISMATCH
 *   7. Certificate was valid when signed           -> CERTIFICATE_EXPIRED
 *   7a. Not signed before the certificate existed  -> TIMESTAMP_BEFORE_CERTIFICATE    (B1)
 *   7b. Received by the deadline, bank's clock     -> SETTLEMENT_DEADLINE_PASSED      (B1)
 *   8. Amount within the certificate's limit       -> OVER_CERTIFICATE_LIMIT
 *   8a. Not from a revoked certificate the
 *       receiver already knew about                -> CERTIFICATE_REVOKED             (B2)
 *   9. Submitter is the payer or the receiver      -> NOT_A_PARTY
 *  10. Same token seen before?                     -> ALREADY_SETTLED (harmless, idempotent),
 *                                                     or a held payment is claimed     (C)
 *  11. Same counter, different token?              -> DOUBLE_SPEND: settle under guarantee, recover, freeze
 *  12. Reserve too small?                          -> OVERSPEND:    settle under guarantee, recover, freeze
 *  13. Otherwise                                   -> SETTLED (or ON_HOLD for a payer's unconfirmed upload, C)
 *
 * Liability rule (bank guarantee): a token that passes checks 1-9 was something the receiver
 * could correctly accept offline, so the receiver is always paid. The bank recovers any shortfall
 * from the payer - first their offline reserve, then their main balance (which may go negative) -
 * and freezes the payer's device. Money from a flagged payment reaches the receiver as HELD for
 * 48 hours (B3). For a phone reported stolen, payments signed after the report are paid by the
 * bank instead of the owner (B2, DESIGN_DECISIONS.md section 1).
 */
@Service
public class SettlementService {

    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

    /** Allow small clock differences between phones when checking certificate dates. */
    private static final long CLOCK_SKEW_SECONDS = 10 * 60;
    /** B1: a payment must reach the bank within this long after its certificate expires. */
    static final Duration SETTLEMENT_GRACE = Duration.ofHours(24);
    /** B3: how long money from a flagged payment is held before the receiver can use it. */
    static final Duration FLAGGED_CREDIT_HOLD = Duration.ofHours(48);

    /** How a token arrived: a normal upload, or the payer's own "seller never confirmed" upload (C). */
    public enum Mode { CLAIM, HOLD }

    private final BankKeyService bankKeyService;
    private final DeviceRepository deviceRepository;
    private final UserRepository userRepository;
    private final OfflinePaymentRepository paymentRepository;
    private final SecurityEventRepository eventRepository;
    private final RevocationRepository revocationRepository;
    private final RevocationService revocations;
    private final LedgerService ledger;
    private final Clock clock;

    public SettlementService(BankKeyService bankKeyService, DeviceRepository deviceRepository,
                             UserRepository userRepository, OfflinePaymentRepository paymentRepository,
                             SecurityEventRepository eventRepository, RevocationRepository revocationRepository,
                             RevocationService revocations, LedgerService ledger, Clock clock) {
        this.bankKeyService = bankKeyService;
        this.deviceRepository = deviceRepository;
        this.userRepository = userRepository;
        this.paymentRepository = paymentRepository;
        this.eventRepository = eventRepository;
        this.revocationRepository = revocationRepository;
        this.revocations = revocations;
        this.ledger = ledger;
        this.clock = clock;
    }

    /** A payment the receiver (or the payer, once the seller confirmed) uploads: settle it. */
    @Transactional
    public SettlementResult settle(String rawToken, String submittedByUserId) {
        return process(rawToken, submittedByUserId, Mode.CLAIM);
    }

    /** C: a payment the payer signed but the seller never confirmed: hold the money for the seller to claim. */
    @Transactional
    public SettlementResult holdUnconfirmed(String rawToken, String payerUserId) {
        return process(rawToken, payerUserId, Mode.HOLD);
    }

    private SettlementResult process(String rawToken, String submittedByUserId, Mode mode) {
        Instant now = clock.instant();

        // 1. Parse
        PaymentToken token;
        try {
            token = PaymentToken.fromBase64Url(rawToken);
        } catch (ProtocolException e) {
            return reject(null, null, SecurityEventType.MALFORMED_TOKEN, submittedByUserId, e.getMessage());
        }
        String paymentId = token.paymentId();
        PayerCertificate cert = token.certificate();

        // 2-4. Cryptographic checks (the same ones the receiver's phone ran offline)
        if (!cert.isSignedBy(bankKeyService.publicKey())) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.FORGED_CERTIFICATE, submittedByUserId,
                    "Certificate was not issued by the bank");
        }
        if (cert.deviceId() != token.payerDeviceId()) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.CERTIFICATE_DEVICE_MISMATCH,
                    submittedByUserId, "Certificate belongs to a different device");
        }
        if (!token.isSignedByCertifiedPayer()) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.TAMPERED_TOKEN, submittedByUserId,
                    "Payer signature does not match the payment details");
        }

        // 5. Devices (read without locks first, just to learn who the two parties are)
        var payerInfo = deviceRepository.findOwner(token.payerDeviceId()).orElse(null);
        var receiverInfo = deviceRepository.findOwner(token.receiverDeviceId()).orElse(null);
        if (payerInfo == null || receiverInfo == null) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.UNKNOWN_DEVICE, submittedByUserId,
                    payerInfo == null ? "Unknown payer device" : "Unknown receiver device");
        }

        // 6-8. Certificate consistency
        if (!Arrays.equals(cert.publicKey(), payerInfo.getPublicKey())) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.KEY_MISMATCH, submittedByUserId,
                    "Certificate key does not match the registered device key");
        }
        if (token.timestamp() > cert.expiresAt() + CLOCK_SKEW_SECONDS) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.CERTIFICATE_EXPIRED, submittedByUserId,
                    "Payment was signed after the payer's certificate expired");
        }
        // 7a. The payer's clock is untrusted; a date before the certificate existed is a tampered app (B1)
        if (token.timestamp() < cert.issuedAt() - CLOCK_SKEW_SECONDS) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.TIMESTAMP_BEFORE_CERTIFICATE, submittedByUserId,
                    "Payment claims to be signed before its certificate was issued");
        }
        // 7b. The hard limit, on the BANK's clock: a backdated payment can't be cashed after the deadline (B1).
        //     A payment that already settled may still be re-uploaded late; check 10 answers ALREADY_SETTLED.
        Instant deadline = Instant.ofEpochSecond(cert.expiresAt()).plus(SETTLEMENT_GRACE);
        if (now.isAfter(deadline) && paymentRepository.findStatus(paymentId).orElse(null) != PaymentStatus.SETTLED) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.SETTLEMENT_DEADLINE_PASSED, submittedByUserId,
                    "Received " + Duration.between(deadline, now).toHours() + "h after the settlement deadline " + deadline);
        }
        if (token.amountKobo() <= 0 || token.amountKobo() > cert.limitKobo()) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.OVER_CERTIFICATE_LIMIT,
                    submittedByUserId, "Amount exceeds what the certificate allows");
        }

        String payerUserId = payerInfo.getUserId();
        String receiverUserId = receiverInfo.getUserId();

        // 8a. Revoked certificate (B2). Signed after the freeze AND the receiver's phone already had the
        //     revocation list -> its app should have refused it. Signed after the freeze but the receiver
        //     hadn't synced yet -> paid; the liability rule decides who pays when the money moves.
        Long revocationAfterFreeze = null;
        Optional<RevokedCertificate> revoked = revocations.find(cert.serial());
        if (revoked.isPresent() && token.timestamp() >= revoked.get().getRevokedAt().getEpochSecond()) {
            Instant receiverLastSync = userRepository.findLastSyncAt(receiverUserId).orElse(null);
            boolean receiverKnew = receiverLastSync != null && !receiverLastSync.isBefore(revoked.get().getRevokedAt());
            if (receiverKnew || mode == Mode.HOLD) {
                return reject(paymentId, token.payerDeviceId(), SecurityEventType.CERTIFICATE_REVOKED, submittedByUserId,
                        "Signed after the payer's phone was frozen at " + revoked.get().getRevokedAt()
                                + (receiverKnew ? "; the receiver's phone already had the revocation list"
                                : "; a frozen phone can't put its own payments on hold"));
            }
            revocationAfterFreeze = revoked.get().getRevocationId();
        }

        // 9. Only the two parties may submit a payment; only the payer may put one on hold
        boolean isParty = submittedByUserId.equals(payerUserId) || submittedByUserId.equals(receiverUserId);
        if (!isParty || (mode == Mode.HOLD && !submittedByUserId.equals(payerUserId))) {
            return reject(paymentId, token.payerDeviceId(), SecurityEventType.NOT_A_PARTY, submittedByUserId,
                    mode == Mode.HOLD && isParty ? "Only the payer can report an unconfirmed payment"
                            : "Only the payer or the receiver can submit this payment");
        }

        // Lock order is always: users (sorted by id), then the payer's device, then (theft only) its revocation.
        // OfflineWalletService locks user then device too, so the two can never deadlock each other.
        User payer;
        User receiver;
        if (payerUserId.compareTo(receiverUserId) <= 0) {
            payer = userRepository.findByIdForUpdate(payerUserId).orElseThrow();
            receiver = payerUserId.equals(receiverUserId) ? payer : userRepository.findByIdForUpdate(receiverUserId).orElseThrow();
        } else {
            receiver = userRepository.findByIdForUpdate(receiverUserId).orElseThrow();
            payer = userRepository.findByIdForUpdate(payerUserId).orElseThrow();
        }
        Device payerDevice = deviceRepository.findByIdForUpdate(token.payerDeviceId()).orElseThrow();

        // 10. Idempotency (checked under the locks, so two simultaneous syncs cannot both settle)
        var existing = paymentRepository.findByPaymentId(paymentId);
        if (existing.isPresent()) {
            OfflinePayment p = existing.get();
            if (p.getStatus() == PaymentStatus.ON_HOLD && mode == Mode.CLAIM) {
                return claimHeld(p, receiver, submittedByUserId, now);   // C: the seller (or a confirming payer) claims it
            }
            if (p.getStatus() == PaymentStatus.RELEASED) {
                return reject(paymentId, token.payerDeviceId(), SecurityEventType.SETTLEMENT_DEADLINE_PASSED, submittedByUserId,
                        "Nobody claimed this payment before the deadline; it went back to the payer");
            }
            SettlementResult.Status status = p.getStatus() == PaymentStatus.ON_HOLD
                    ? SettlementResult.Status.ON_HOLD : SettlementResult.Status.ALREADY_SETTLED;
            return new SettlementResult(paymentId, status, null, p.getFraudFlag(), Money.toNaira(p.getAmountKobo()),
                    p.getPayerName(), p.getReceiverName(), status == SettlementResult.Status.ON_HOLD ? "Already on hold" : "Already settled");
        }

        // 11-12. Fraud checks
        boolean counterReused = !paymentRepository
                .findByPayerDeviceIdAndCounter(token.payerDeviceId(), token.counter()).isEmpty();
        boolean overspend = payerDevice.getReservedKobo() < token.amountKobo();
        FraudFlag flag = counterReused ? FraudFlag.DOUBLE_SPEND : overspend ? FraudFlag.OVERSPEND : FraudFlag.NONE;

        // Move the money: from the reserve first, any shortfall from the payer's main balance.
        // The ledger changes the balances and records the matching double-entry rows together.
        long amount = token.amountKobo();
        long fromReserve = Math.min(payerDevice.getReservedKobo(), amount);
        long shortfall = amount - fromReserve;
        boolean creditHeld = flag != FraudFlag.NONE;   // B3
        long recoveredFromMain = 0;
        long bankAbsorbed = 0;

        // Locked (never read unlocked first: a cached copy would hide another payment's refund)
        Revocation theft = mode == Mode.CLAIM && revocationAfterFreeze != null
                ? revocationRepository.findByIdForUpdate(revocationAfterFreeze)
                        .filter(r -> r.getReason() == RevocationReason.REPORTED_STOLEN).orElse(null)
                : null;
        if (mode == Mode.HOLD) {
            ledger.holdUnclaimedPayment(paymentId, payer, payerDevice, fromReserve, shortfall);
            recoveredFromMain = shortfall;
        } else if (theft != null) {
            // B2 liability rule, row 2: the owner reported the theft and the seller couldn't have known.
            // The seller is paid, the owner is refunded the reserve the thief spent (capped at the offline
            // balance when frozen), and any shortfall comes from the bank, not the owner.
            Revocation rev = theft;
            long refund = Math.min(fromReserve, rev.getReserveAtRevocationKobo() - rev.getRefundedKobo());
            rev.setRefundedKobo(rev.getRefundedKobo() + refund);
            revocationRepository.save(rev);
            ledger.settleAfterReportedTheft(paymentId, payer, payerDevice, receiver, fromReserve, shortfall, refund, creditHeld);
            bankAbsorbed = shortfall + refund;
        } else {
            ledger.settleOfflinePayment(paymentId, payer, payerDevice, receiver, fromReserve, shortfall, creditHeld);
            recoveredFromMain = shortfall;
        }
        payerDevice.setHighestCounterSeen(Math.max(payerDevice.getHighestCounterSeen(), token.counter()));

        if (flag != FraudFlag.NONE) {
            String why = flag == FraudFlag.DOUBLE_SPEND
                    ? "Double-spend: counter " + token.counter() + " used for two different payments"
                    : "Overspend: offline payments exceeded the reserved amount";
            if (payerDevice.getStatus() == DeviceStatus.ACTIVE) {
                payerDevice.setStatus(DeviceStatus.FROZEN);
                payerDevice.setFrozenAt(now);
                payerDevice.setFrozenReason(why);
                revocations.revokeAll(payerDevice, RevocationReason.FRAUD_DETECTED, why);   // B2: tell other sellers
            }
            recordEvent(flag == FraudFlag.DOUBLE_SPEND ? SecurityEventType.DOUBLE_SPEND_DETECTED
                            : SecurityEventType.OVERSPEND_DETECTED,
                    paymentId, token.payerDeviceId(), submittedByUserId,
                    why + (bankAbsorbed > 0 ? " (reported-stolen phone: the bank paid ₦" + Money.toNaira(bankAbsorbed) + ")"
                            : " (recovered ₦" + Money.toNaira(recoveredFromMain) + " from main balance)"));
            log.warn("Fraud flag {} on device {} - device frozen", flag, payerDevice.getId());
        }

        OfflinePayment payment = new OfflinePayment();
        payment.setPaymentId(paymentId);
        payment.setPayerDeviceId(token.payerDeviceId());
        payment.setReceiverDeviceId(token.receiverDeviceId());
        payment.setPayerUserId(payerUserId);
        payment.setReceiverUserId(receiverUserId);
        payment.setPayerName(payer.getDisplayName());
        payment.setReceiverName(receiver.getDisplayName());
        payment.setAmountKobo(amount);
        payment.setCounter(token.counter());
        payment.setNonce(token.nonce());
        payment.setCertificateSerial(cert.serial());
        payment.setCertificateExpiresAt(Instant.ofEpochSecond(cert.expiresAt()));
        payment.setSignedAt(Instant.ofEpochSecond(token.timestamp()));
        payment.setSubmittedByUserId(submittedByUserId);
        payment.setFraudFlag(flag);
        payment.setRecoveredFromMainKobo(recoveredFromMain);
        payment.setBankAbsorbedKobo(bankAbsorbed);
        payment.setRawToken(rawToken.trim());
        if (mode == Mode.HOLD) {
            payment.setStatus(PaymentStatus.ON_HOLD);
            payment.setSettledAt(null);
        } else {
            payment.setStatus(PaymentStatus.SETTLED);
            payment.setSettledAt(now);
            if (creditHeld) payment.setReceiverCreditHeldUntil(now.plus(FLAGGED_CREDIT_HOLD));
        }

        userRepository.save(payer);
        if (receiver != payer) userRepository.save(receiver);
        deviceRepository.save(payerDevice);
        paymentRepository.save(payment);
        if (mode == Mode.CLAIM) flagIfPaidByFrozenDevices(receiver);

        if (mode == Mode.HOLD) {
            return new SettlementResult(paymentId, SettlementResult.Status.ON_HOLD, null, flag, Money.toNaira(amount),
                    payer.getDisplayName(), receiver.getDisplayName(),
                    "On hold until " + deadline + ": paid to " + receiver.getDisplayName() + " if they claim it, otherwise returned to you");
        }
        String message = switch (flag) {
            case NONE -> bankAbsorbed > 0 ? "Settled - the payer's phone was reported stolen, so the bank covered it" : "Settled";
            case DOUBLE_SPEND -> "Settled under bank guarantee - payer double-spent and has been frozen; credit held for review";
            case OVERSPEND -> "Settled under bank guarantee - payer overspent and has been frozen; credit held for review";
        };
        return new SettlementResult(paymentId, SettlementResult.Status.SETTLED, null, flag,
                Money.toNaira(amount), payer.getDisplayName(), receiver.getDisplayName(), message);
    }

    /** C: a held payment is claimed before its deadline (the 7b check already ran): hold -> receiver. */
    private SettlementResult claimHeld(OfflinePayment p, User receiver, String submittedBy, Instant now) {
        boolean creditHeld = p.getFraudFlag() != FraudFlag.NONE;
        ledger.claimHeldPayment(p.getPaymentId(), p.getPayerUserId(), receiver, p.getAmountKobo(), creditHeld);
        p.setStatus(PaymentStatus.SETTLED);
        p.setSettledAt(now);
        p.setSubmittedByUserId(submittedBy);
        if (creditHeld) p.setReceiverCreditHeldUntil(now.plus(FLAGGED_CREDIT_HOLD));
        userRepository.save(receiver);
        paymentRepository.save(p);
        flagIfPaidByFrozenDevices(receiver);
        return new SettlementResult(p.getPaymentId(), SettlementResult.Status.SETTLED, null, p.getFraudFlag(),
                Money.toNaira(p.getAmountKobo()), p.getPayerName(), p.getReceiverName(), "Settled - the held payment was claimed");
    }

    /** B3: an account that has been paid by two or more frozen devices is put under review. */
    private void flagIfPaidByFrozenDevices(User receiver) {
        if (receiver.isUnderReview()) return;
        long frozenPayers = paymentRepository.countFrozenPayersOf(receiver.getId());
        if (frozenPayers >= 2) {
            receiver.setUnderReview(true);
            receiver.setReviewReason("Received payments from " + frozenPayers + " frozen devices");
            userRepository.save(receiver);
            log.warn("Account {} put under review: paid by {} frozen devices", receiver.getId(), frozenPayers);
        }
    }

    public List<OfflinePayment> paymentsFor(String userId) {
        return paymentRepository.findByPayerUserIdOrReceiverUserIdOrderByIdDesc(userId, userId);
    }

    private SettlementResult reject(String paymentId, Long payerDeviceId, SecurityEventType type,
                                    String submittedBy, String message) {
        recordEvent(type, paymentId, payerDeviceId, submittedBy, message);
        return SettlementResult.rejected(paymentId, type, message);
    }

    private void recordEvent(SecurityEventType type, String paymentId, Long payerDeviceId,
                             String submittedBy, String detail) {
        SecurityEvent event = new SecurityEvent();
        event.setType(type);
        event.setPaymentId(paymentId);
        event.setPayerDeviceId(payerDeviceId);
        event.setSubmittedByUserId(submittedBy);
        event.setDetail(detail != null && detail.length() > 255 ? detail.substring(0, 255) : detail);
        eventRepository.save(event);
    }
}
