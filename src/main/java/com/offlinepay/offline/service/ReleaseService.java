package com.offlinepay.offline.service;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.offline.model.OfflinePayment;
import com.offlinepay.offline.model.PaymentStatus;
import com.offlinepay.offline.repository.OfflinePaymentRepository;
import com.offlinepay.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * The two scheduled jobs that let held money go:
 *   - B3: money from a flagged payment, held 48 hours, joins the receiver's main balance
 *         (unless the account is under review).
 *   - C ("release_unclaimed"): a payment the payer put on hold that nobody claimed by the
 *         settlement deadline (certificate expiry + 24 hours) goes back to the payer.
 * Each release runs in its own transaction and locks the user first, then re-reads the payment,
 * so it can never race a settlement of the same payment.
 */
@Service
public class ReleaseService {

    private static final Logger log = LoggerFactory.getLogger(ReleaseService.class);

    private final OfflinePaymentRepository payments;
    private final UserRepository users;
    private final LedgerService ledger;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ReleaseService(OfflinePaymentRepository payments, UserRepository users, LedgerService ledger,
                          TransactionTemplate tx, Clock clock) {
        this.payments = payments;
        this.users = users;
        this.ledger = ledger;
        this.tx = tx;
        this.clock = clock;
    }

    /** B3, every 10 minutes. Returns how many credits were released. */
    @Scheduled(fixedRate = 10 * 60 * 1000, initialDelay = 2 * 60 * 1000)
    public int releaseHeldCredits() {
        int released = 0;
        for (Long id : payments.findHeldCreditsDue(clock.instant())) {
            if (Boolean.TRUE.equals(tx.execute(s -> releaseHeldCredit(id)))) released++;
        }
        if (released > 0) log.info("Released {} held credit(s)", released);
        return released;
    }

    private boolean releaseHeldCredit(long paymentId) {
        // Lock the user before loading the payment, so the payment is read fresh under the lock
        User receiver = users.findByIdForUpdate(payments.findReceiverUserId(paymentId).orElseThrow()).orElseThrow();
        OfflinePayment p = payments.findById(paymentId).orElseThrow();
        if (p.isReceiverCreditReleased() || receiver.isUnderReview()) return false; // under review: stays held
        ledger.releaseHeldCredit(p.getPaymentId(), receiver, p.getAmountKobo());
        p.setReceiverCreditReleased(true);
        users.save(receiver);
        payments.save(p);
        return true;
    }

    /** C, "release_unclaimed", every 10 minutes. Returns how many payments went back to their payers. */
    @Scheduled(fixedRate = 10 * 60 * 1000, initialDelay = 3 * 60 * 1000)
    public int releaseUnclaimed() {
        return release(payments.findUnclaimedDue(cutoff()));
    }

    /** C: also run at the payer's own sync, so the money is back the moment they come online. */
    public int releaseUnclaimedFor(String payerUserId) {
        return release(payments.findUnclaimedDueFor(payerUserId, cutoff()));
    }

    /** Payments whose certificate expired before this moment are past the 24-hour grace. */
    private Instant cutoff() {
        return clock.instant().minus(SettlementService.SETTLEMENT_GRACE);
    }

    private int release(List<Long> ids) {
        int released = 0;
        for (Long id : ids) {
            if (Boolean.TRUE.equals(tx.execute(s -> releaseOne(id)))) released++;
        }
        if (released > 0) log.info("Released {} unclaimed payment(s) back to their payers", released);
        return released;
    }

    private boolean releaseOne(long paymentId) {
        User payer = users.findByIdForUpdate(payments.findPayerUserId(paymentId).orElseThrow()).orElseThrow();
        OfflinePayment p = payments.findById(paymentId).orElseThrow();
        if (p.getStatus() != PaymentStatus.ON_HOLD) return false; // claimed meanwhile
        ledger.releaseHeldPayment(p.getPaymentId(), payer, p.getAmountKobo());
        p.setStatus(PaymentStatus.RELEASED);
        p.setReleasedAt(clock.instant());
        users.save(payer);
        payments.save(p);
        return true;
    }

    /** B3: the bank has reviewed an account; its held money is released at the next run. */
    @Transactional
    public User clearReview(String userId) {
        User u = users.findByIdForUpdate(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "Account not found"));
        u.setUnderReview(false);
        u.setReviewReason(null);
        return users.save(u);
    }
}
