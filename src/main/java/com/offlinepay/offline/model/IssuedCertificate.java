package com.offlinepay.offline.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Every payer certificate the bank has signed, so a freeze can revoke all of a device's live ones (B2). */
@Entity
@Table(name = "issued_certificates")
@Getter
@Setter
@NoArgsConstructor
public class IssuedCertificate {

    @Id
    private Long serial;

    @Column(nullable = false)
    private long deviceId;

    @Column(nullable = false)
    private long limitKobo;

    @Column(nullable = false)
    private Instant issuedAt;

    @Column(nullable = false)
    private Instant expiresAt;
}
