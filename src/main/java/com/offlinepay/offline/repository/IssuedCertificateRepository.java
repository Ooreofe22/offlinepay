package com.offlinepay.offline.repository;

import com.offlinepay.offline.model.IssuedCertificate;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface IssuedCertificateRepository extends JpaRepository<IssuedCertificate, Long> {
    /** The device's certificates that are still valid at the given time. */
    List<IssuedCertificate> findByDeviceIdAndExpiresAtAfter(long deviceId, Instant time);
}
