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

    @Enumerated(EnumType.STRING)
    private UserStatus status = UserStatus.ACTIVE;

    private Instant createdAt = Instant.now();
    private Instant updatedAt = Instant.now();
}
