package com.offlinepay.offline.repository;

import com.offlinepay.offline.model.RevokedCertificate;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface RevokedCertificateRepository extends JpaRepository<RevokedCertificate, Long> {
    /** What the sync response sends: certificates revoked since the cutoff that haven't expired yet. */
    List<RevokedCertificate> findByRevokedAtAfterAndExpiresAtAfterOrderByRevokedAtDesc(Instant revokedAfter, Instant expiresAfter);
}
