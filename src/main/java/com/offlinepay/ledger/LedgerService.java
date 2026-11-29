package com.offlinepay.ledger;

import com.offlinepay.model.User;
import com.offlinepay.offline.model.Device;
import com.offlinepay.offline.repository.DeviceRepository;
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
 */
@Service
public class LedgerService {

    private final LedgerEntryRepository entries;
    private final UserRepository userRepository;
    private final DeviceRepository deviceRepository;

    public LedgerService(LedgerEntryRepository entries, UserRepository userRepository, DeviceRepository deviceRepository) {
        this.entries = entries;
        this.userRepository = userRepository;
        this.deviceRepository = deviceRepository;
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
     * A settled offline payment: payer's reserve (and, for fraud, payer's main balance) -> receiver's main.
     * fromReserve + fromMain must equal the payment amount (hard rule 6: reserve first).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void settleOfflinePayment(String paymentId, User payer, Device payerDevice, User receiver,
                                     long fromReserve, long fromMain) {
        String txn = newTransactionId();
        if (fromReserve > 0) changeReserve(payerDevice, -fromReserve, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
        if (fromMain > 0) changeMain(payer, -fromMain, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
        changeMain(receiver, fromReserve + fromMain, txn, LedgerEntryType.OFFLINE_PAYMENT, paymentId);
    }

    /** A user's statement, newest first. */
    @Transactional(readOnly = true)
    public List<LedgerEntry> statement(String userId) {
        return entries.findByUserIdOrderByIdDesc(userId);
    }

    /**
     * Checks the books: every transaction sums to zero, the whole ledger sums to zero, and every
     * stored balance equals the sum of its ledger entries.
     */
    @Transactional(readOnly = true)
    public Reconciliation reconcile() {
        List<String> problems = new ArrayList<>();

        Map<String, Long> mainTotals = new HashMap<>();
        entries.userMainTotals().forEach(t -> mainTotals.put(t.getId(), t.getTotal()));
        userRepository.findAll().forEach(u -> {
            long expected = mainTotals.getOrDefault(u.getId(), 0L);
            if (u.getBalanceKobo() != expected) {
                problems.add("User " + u.getId() + " main balance is " + u.getBalanceKobo() + " kobo, ledger says " + expected);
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

        List<String> unbalanced = entries.unbalancedTransactions();
        unbalanced.forEach(t -> problems.add("Transaction " + t + " does not add up to zero"));
        long total = entries.sumOfAllEntries();
        if (total != 0) problems.add("The whole ledger adds up to " + total + " kobo instead of zero");

        return new Reconciliation(problems.isEmpty(), Instant.now(), entries.count(), problems);
    }

    public record Reconciliation(boolean balanced, Instant checkedAt, long entries, List<String> problems) {}

    // ---- the only places balances change ----

    private void changeMain(User user, long delta, String txn, LedgerEntryType type, String reference) {
        user.setBalanceKobo(user.getBalanceKobo() + delta);
        user.setUpdatedAt(Instant.now());
        record(txn, LedgerAccount.USER_MAIN, user.getId(), null, type, delta, user.getBalanceKobo(), reference);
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
