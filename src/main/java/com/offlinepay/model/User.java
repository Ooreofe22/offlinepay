package com.offlinepay.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
@Getter
@Setter
@NoArgsConstructor
public class User {

    @Id
    private String id = UUID.randomUUID().toString();

    @Column(unique = true, nullable = false)
    private String email;

    // Name shown to the other person during an offline payment ("Payment from Ada")
    @Column(nullable = false)
    private String displayName;

    private String bvn; // optional, 11 digits, format-checked only

    /** Main (online) balance in kobo. Only LedgerService changes it. May go negative after fraud recovery. */
    @Column(nullable = false)
    private long balanceKobo = 0;

    /**
     * Money received from flagged (fraudulent) payments, held by the bank for 48 hours before it joins the
     * main balance (B3). Counted as the user's, but it can't be loaded into an offline wallet yet.
     */
    @Column(nullable = false)
    private long heldKobo = 0;

    /** Set when an account receives from two or more frozen devices. Held money stays held until a review. */
    @Column(nullable = false)
    private boolean underReview = false;

    @Column(length = 200)
    private String reviewReason;

    /** When this user's phone last received the revocation list, i.e. its last sync (B2). */
    private Instant lastSyncAt;

    @Enumerated(EnumType.STRING)
    private UserStatus status = UserStatus.ACTIVE;

    private Instant createdAt = Instant.now();
    private Instant updatedAt = Instant.now();
}
