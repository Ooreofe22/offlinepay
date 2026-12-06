package com.offlinepay.ledger;

import com.offlinepay.model.User;
import com.offlinepay.offline.model.Device;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.offline.repository.OfflinePaymentRepository;
import com.offlinepay.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * The only code that changes a balance. Each method moves money AND records the matching
 * ledger entries in the caller's transaction, so the stored balances and the ledger can
 * never drift apart. Callers must already hold the row locks (users sorted by id, then device).
 *
 * Every transaction's entries add up to zero, which is what makes this double-entry.
 *
 * Accounts: a user's MAIN balance and HELD balance (B3), a device's offline RESERVE, the
 * PAYMENT_HOLD pool of unclaimed payments (C), and the bank's own FUNDING account.
 */
@Service
public class LedgerService {

    private final LedgerEntryRepository entries;
    private final UserRepository userRepository;
    private final DeviceRepository deviceRepository;
    private final OfflinePaymentRepository paymentRepository;

    public LedgerService(LedgerEntryRepository entries, UserRepository userRepository, DeviceRepository deviceRepository,
                         OfflinePaymentRepository paymentRepository) {
        this.entries = entries;
        this.userRepository = userRepository;
        this.deviceRepository = deviceRepository;
        this.paymentRepository = paymentRepository;
    }

    /** Test naira for a new account: bank funding -> user main. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void creditSignupBonus(User user, long amountKobo) {
        String txn = newTransactionId();
        changeMain(user, +amountKobo, txn, LedgerEntryType.SIGNUP_BONUS, null);
        bank(-amountKobo, txn, LedgerEntryType.SIGNUP_BONUS, null);
    }

    /** User main -> device reserve. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void loadOfflineWallet(User user, Device device, long amountKobo) {
        String txn = newTransactionId();
        changeMain(user, -amountKobo, txn, LedgerEntryType.WALLET_LOAD, null);
        changeReserve(device, +amountKobo, txn, LedgerEntryType.WALLET_LOAD, null);
    }

    /** Device reserve -> user main. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void unloadOfflineWallet(User user, Device device, long amountKobo) {
        String txn = newTransactionId();
        changeReserve(device, -amountKobo, txn, LedgerEntryType.WALLET_UNLOAD, null);
        changeMain(user, +amountKobo, txn, LedgerEntryType.WALLET_UNLOAD, null);
    }

    /**
     * A settled offline payment: payer's reserve (and, for fraud, payer's main balance) -> receiver.
     * fromReserve + fromMain = the payment amount (hard rule 6: reserve first).
     * creditHeld: the payment was flagged, so the receiver's credit goes to their HELD balance (B3).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void settleOfflinePayment(String paymentId, User payer, Device payerDevice, User receiver,
                                     long fromReserve, long fromMain, boolean creditHeld) {
        String txn = newTransactionId();
        if (fromReserve > 0) changeReserve(payerDevice, -fromReserve, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
        if (fromMain > 0) changeMain(payer, -fromMain, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
        credit(receiver, fromReserve + fromMain, creditHeld, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
    }

    /**
     * B2 liability rule: a payment signed AFTER the owner reported the phone stolen, to a seller who
     * hadn't synced the freeze yet. The seller is paid; the owner is not charged beyond the reserve
     * the thief spent, and the bank refunds that reserve (capped at the offline balance at the freeze).
     * Any shortfall beyond the reserve (a tampered app) comes from the bank, not the owner.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void settleAfterReportedTheft(String paymentId, User owner, Device stolenDevice, User receiver,
                                         long fromReserve, long fromBank, long refundToOwner, boolean creditHeld) {
        String txn = newTransactionId();
        if (fromReserve > 0) changeReserve(stolenDevice, -fromReserve, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
        if (fromBank > 0) bank(-fromBank, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
        credit(receiver, fromReserve + fromBank, creditHeld, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
        if (refundToOwner > 0) {
            String refund = newTransactionId();
            bank(-refundToOwner, refund, LedgerEntryType.STOLEN_DEVICE_REFUND, paymentId);
            changeMain(owner, +refundToOwner, refund, LedgerEntryType.STOLEN_DEVICE_REFUND, paymentId);
        }
    }

    /** C: the payer reported a payment the seller never confirmed: reserve (+ main) -> PAYMENT_HOLD. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void holdUnclaimedPayment(String paymentId, User payer, Device payerDevice, long fromReserve, long fromMain) {
        String txn = newTransactionId();
        if (fromReserve > 0) changeReserve(payerDevice, -fromReserve, txn, LedgerEntryType.PAYMENT_ON_HOLD, paymentId);
        if (fromMain > 0) changeMain(payer, -fromMain, txn, LedgerEntryType.PAYMENT_ON_HOLD, paymentId);
        record(txn, LedgerAccount.PAYMENT_HOLD, payer.getId(), null, LedgerEntryType.PAYMENT_ON_HOLD,
                fromReserve + fromMain, null, paymentId);
    }

    /** C: the receiver claimed a held payment before the deadline: PAYMENT_HOLD -> receiver. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void claimHeldPayment(String paymentId, String payerUserId, User receiver, long amountKobo, boolean creditHeld) {
        String txn = newTransactionId();
        record(txn, LedgerAccount.PAYMENT_HOLD, payerUserId, null, LedgerEntryType.HOLD_CLAIMED, -amountKobo, null, paymentId);
        credit(receiver, amountKobo, creditHeld, txn, LedgerEntryType.HOLD_CLAIMED, paymentId);
    }

    /** C: nobody claimed it before the deadline: PAYMENT_HOLD -> payer's main balance. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseHeldPayment(String paymentId, User payer, long amountKobo) {
        String txn = newTransactionId();
        record(txn, LedgerAccount.PAYMENT_HOLD, payer.getId(), null, LedgerEntryType.HOLD_RELEASED, -amountKobo, null, paymentId);
        changeMain(payer, +amountKobo, txn, LedgerEntryType.HOLD_RELEASED, paymentId);
    }

    /** B3: 48 hours after a flagged payment, its held credit joins the receiver's main balance. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseHeldCredit(String paymentId, User receiver, long amountKobo) {
        String txn = newTransactionId();
        changeHeld(receiver, -amountKobo, txn, LedgerEntryType.HELD_CREDIT_RELEASE, paymentId);
        changeMain(receiver, +amountKobo, txn, LedgerEntryType.HELD_CREDIT_RELEASE, paymentId);
    }

    /** A user's statement, newest first. */
    @Transactional(readOnly = true)
    public List<LedgerEntry> statement(String userId) {
        return entries.findByUserIdOrderByIdDesc(userId);
    }

    /**
     * Checks the books: every transaction sums to zero, the whole ledger sums to zero, every
     * stored balance equals the sum of its ledger entries, and the hold pool equals the
     * payments still on hold.
     */
    @Transactional(readOnly = true)
    public Reconciliation reconcile() {
        List<String> problems = new ArrayList<>();

        Map<String, Long> mainTotals = new HashMap<>();
        entries.userMainTotals().forEach(t -> mainTotals.put(t.getId(), t.getTotal()));
        Map<String, Long> heldTotals = new HashMap<>();
        entries.userHeldTotals().forEach(t -> heldTotals.put(t.getId(), t.getTotal()));
        userRepository.findAll().forEach(u -> {
            long main = mainTotals.getOrDefault(u.getId(), 0L);
            if (u.getBalanceKobo() != main) {
                problems.add("User " + u.getId() + " main balance is " + u.getBalanceKobo() + " kobo, ledger says " + main);
            }
            long held = heldTotals.getOrDefault(u.getId(), 0L);
            if (u.getHeldKobo() != held) {
                problems.add("User " + u.getId() + " held balance is " + u.getHeldKobo() + " kobo, ledger says " + held);
            }
        });

        Map<Long, Long> reserveTotals = new HashMap<>();
        entries.deviceReserveTotals().forEach(t -> reserveTotals.put(t.getId(), t.getTotal()));
        deviceRepository.findAll().forEach(d -> {
            long expected = reserveTotals.getOrDefault(d.getId(), 0L);
            if (d.getReservedKobo() != expected) {
                problems.add("Device " + d.getId() + " reserve is " + d.getReservedKobo() + " kobo, ledger says " + expected);
            }
        });

        long holdPool = entries.paymentHoldTotal(), onHold = paymentRepository.onHoldTotalKobo();
        if (holdPool != onHold) {
            problems.add("Hold pool is " + holdPool + " kobo, but payments on hold add up to " + onHold);
        }

        entries.unbalancedTransactions().forEach(t -> problems.add("Transaction " + t + " does not add up to zero"));
        long total = entries.sumOfAllEntries();
        if (total != 0) problems.add("The whole ledger adds up to " + total + " kobo instead of zero");

        return new Reconciliation(problems.isEmpty(), Instant.now(), entries.count(), problems);
    }

    public record Reconciliation(boolean balanced, Instant checkedAt, long entries, List<String> problems) {}

    // ---- the only places balances change ----

    private void credit(User receiver, long amount, boolean held, String txn, LedgerEntryType type, String reference) {
        if (held) changeHeld(receiver, +amount, txn, type, reference);
        else changeMain(receiver, +amount, txn, type, reference);
    }

    private void changeMain(User user, long delta, String txn, LedgerEntryType type, String reference) {
        user.setBalanceKobo(user.getBalanceKobo() + delta);
        user.setUpdatedAt(Instant.now());
        record(txn, LedgerAccount.USER_MAIN, user.getId(), null, type, delta, user.getBalanceKobo(), reference);
    }

    private void changeHeld(User user, long delta, String txn, LedgerEntryType type, String reference) {
        user.setHeldKobo(user.getHeldKobo() + delta);
        user.setUpdatedAt(Instant.now());
        record(txn, LedgerAccount.USER_HELD, user.getId(), null, type, delta, user.getHeldKobo(), reference);
    }

    private void changeReserve(Device device, long delta, String txn, LedgerEntryType type, String reference) {
        device.setReservedKobo(device.getReservedKobo() + delta);
        device.setUpdatedAt(Instant.now());
        record(txn, LedgerAccount.DEVICE_RESERVE, device.getUser().getId(), device.getId(), type, delta,
                device.getReservedKobo(), reference);
    }

    private void bank(long delta, String txn, LedgerEntryType type, String reference) {
        record(txn, LedgerAccount.BANK_FUNDING, null, null, type, delta, null, reference);
    }

    private void record(String txn, LedgerAccount account, String userId, Long deviceId, LedgerEntryType type,
                        long amountKobo, Long balanceAfter, String reference) {
        LedgerEntry e = new LedgerEntry();
        e.setTransactionId(txn);
        e.setAccount(account);
        e.setUserId(userId);
        e.setDeviceId(deviceId);
        e.setType(type);
        e.setAmountKobo(amountKobo);
        e.setBalanceAfterKobo(balanceAfter);
        e.setReference(reference);
        entries.save(e);
    }

    private static String newTransactionId() {
        return UUID.randomUUID().toString();
    }
}
