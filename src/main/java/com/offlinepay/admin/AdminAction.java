package com.offlinepay.admin;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Audit trail of every change made from the admin portal. Rows are only inserted.
 * The admin key is shared, so the trail records where the request came from (IP and
 * browser) rather than a named person; a real bank would record the staff member.
 */
@Entity
@Table(name = "admin_actions")
@Getter
@Setter
@NoArgsConstructor
public class AdminAction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** e.g. SUSPEND_ACCOUNT, FREEZE_DEVICE */
    @Column(nullable = false, length = 40)
    private String action;

    /** ACCOUNT or DEVICE */
    @Column(nullable = false, length = 20)
    private String targetType;

    @Column(nullable = false, length = 36)
    private String targetId;

    @Column(length = 200)
    private String detail;

    @Column(length = 64)
    private String ipAddress;

    @Column(length = 200)
    private String userAgent;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();
}
