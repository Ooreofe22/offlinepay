package com.offlinepay.idempotency;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** The first answer given to a request carrying an Idempotency-Key, kept so a retry gets the same answer. */
@Entity
@Table(name = "idempotency_records",
        uniqueConstraints = @UniqueConstraint(name = "uk_idempotency_user_key", columnNames = {"userId", "idempotencyKey"}))
@Getter
@Setter
@NoArgsConstructor
public class IdempotencyRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 36)
    private String userId;

    @Column(nullable = false, length = 64)
    private String idempotencyKey;

    /** Which action the key was used for, e.g. "wallet.load". */
    @Column(nullable = false, length = 40)
    private String operation;

    /** What was asked, e.g. "amountKobo=500000". A retry must ask for exactly the same thing. */
    @Column(nullable = false, length = 200)
    private String requestFingerprint;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String responseJson;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();
}
