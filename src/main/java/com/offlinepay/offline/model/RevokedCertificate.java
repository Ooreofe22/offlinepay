package com.offlinepay.offline.model;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A certificate that must no longer be accepted. The sync response lists the ones revoked in the last 7 days. */
@Entity
@Table(name = "revoked_certificates")
@Getter
@Setter
@NoArgsConstructor
public class RevokedCertificate {

    @Id
    @JsonSerialize(using = ToStringSerializer.class)
    private Long serial;

    @Column(nullable = false)
    private long revocationId;

    @Column(nullable = false)
    @JsonSerialize(using = ToStringSerializer.class)
    private long deviceId;

    @Column(nullable = false)
    private Instant revokedAt;

    @Column(nullable = false)
    private Instant expiresAt;
}
