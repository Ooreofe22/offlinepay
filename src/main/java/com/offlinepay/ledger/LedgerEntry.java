package com.offlinepay.ledger;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * One line of the double-entry ledger. Rows are only ever inserted, never updated or deleted.
 *
 * Every money movement is one transaction made of two or more entries whose amounts add up
 * to zero: money leaves one account and arrives in another. So the balance on a user or a
 * device can always be checked against the sum of its entries (see LedgerService.reconcile).
 */
@Entity
@Table(name = "ledger_entries")
@Getter
@Setter
@NoArgsConstructor
public class LedgerEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Shared by every entry of one money movement. */
    @Column(nullable = false, length = 36)
    private String transactionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private LedgerAccount account;

    /** Set for USER_MAIN and DEVICE_RESERVE entries. */
    @Column(length = 36)
    private String userId;

    /** Set for DEVICE_RESERVE entries. 63-bit, so sent to browsers as a string. */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long deviceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private LedgerEntryType type;

    /** Positive: money into this account. Negative: money out. */
    @Column(nullable = false)
    private long amountKobo;

    /** The account's balance after this entry. Not kept for BANK_FUNDING. */
    private Long balanceAfterKobo;

    /** What caused it, e.g. the payment ID for OFFLINE_PAYMENT. */
    @Column(length = 64)
    private String reference;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();
}
