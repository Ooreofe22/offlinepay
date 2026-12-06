package com.offlinepay.offline.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** One freeze of one device, and the certificates it revoked (RevokedCertificate rows point here). */
@Entity
@Table(name = "revocations")
@Getter
@Setter
@NoArgsConstructor
public class Revocation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private long deviceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private RevocationReason reason;

    @Column(length = 200)
    private String detail;

    @Column(nullable = false)
    private Instant revokedAt;

    /** The device's offline balance when it was frozen: the most the bank refunds a reported owner. */
    @Column(nullable = false)
    private long reserveAtRevocationKobo;

    /** How much the bank has refunded the owner so far for payments made after this freeze. */
    @Column(nullable = false)
    private long refundedKobo = 0;
}
