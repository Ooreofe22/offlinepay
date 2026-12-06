package com.offlinepay.ledger;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    List<LedgerEntry> findByUserIdOrderByIdDesc(String userId);

    @Query("SELECT COALESCE(SUM(e.amountKobo), 0) FROM LedgerEntry e")
    long sumOfAllEntries();

    /** Transactions whose entries don't add up to zero. Should always be empty. */
    @Query("SELECT e.transactionId FROM LedgerEntry e GROUP BY e.transactionId HAVING SUM(e.amountKobo) <> 0")
    List<String> unbalancedTransactions();

    @Query("SELECT e.userId AS id, SUM(e.amountKobo) AS total FROM LedgerEntry e "
            + "WHERE e.account = com.offlinepay.ledger.LedgerAccount.USER_MAIN GROUP BY e.userId")
    List<UserTotal> userMainTotals();

    @Query("SELECT e.deviceId AS id, SUM(e.amountKobo) AS total FROM LedgerEntry e "
            + "WHERE e.account = com.offlinepay.ledger.LedgerAccount.DEVICE_RESERVE GROUP BY e.deviceId")
    List<DeviceTotal> deviceReserveTotals();

    @Query("SELECT e.userId AS id, SUM(e.amountKobo) AS total FROM LedgerEntry e "
            + "WHERE e.account = com.offlinepay.ledger.LedgerAccount.USER_HELD GROUP BY e.userId")
    List<UserTotal> userHeldTotals();

    @Query("SELECT COALESCE(SUM(e.amountKobo), 0) FROM LedgerEntry e WHERE e.account = com.offlinepay.ledger.LedgerAccount.PAYMENT_HOLD")
    long paymentHoldTotal();

    interface UserTotal {
        String getId();
        Long getTotal();
    }

    interface DeviceTotal {
        Long getId();
        Long getTotal();
    }
}
