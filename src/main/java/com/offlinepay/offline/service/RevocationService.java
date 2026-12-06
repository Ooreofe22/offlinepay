package com.offlinepay.offline.service;

import com.offlinepay.offline.model.*;
import com.offlinepay.offline.repository.IssuedCertificateRepository;
import com.offlinepay.offline.repository.RevocationRepository;
import com.offlinepay.offline.repository.RevokedCertificateRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * B2: the certificate revocation list.
 *
 * A seller's phone offline can only check what is inside a payment, so a frozen phone could keep
 * paying until its certificate expires (up to 7 days). Every freeze therefore revokes all of the
 * device's live certificates, and every sync response carries the list of revoked serials, so
 * sellers' phones learn about the freeze the next time they go online.
 */
@Service
public class RevocationService {

    /** Certificates live 7 days, so a revocation older than that protects nothing and is left off the list. */
    static final Duration LIST_WINDOW = Duration.ofDays(7);

    private final IssuedCertificateRepository issued;
    private final RevocationRepository revocations;
    private final RevokedCertificateRepository revoked;
    private final Clock clock;

    public RevocationService(IssuedCertificateRepository issued, RevocationRepository revocations,
                             RevokedCertificateRepository revoked, Clock clock) {
        this.issued = issued;
        this.revocations = revocations;
        this.revoked = revoked;
        this.clock = clock;
    }

    /** Remembers every certificate the bank signs, so a later freeze can revoke it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordIssued(long serial, long deviceId, long limitKobo, Instant issuedAt, Instant expiresAt) {
        IssuedCertificate c = new IssuedCertificate();
        c.setSerial(serial);
        c.setDeviceId(deviceId);
        c.setLimitKobo(limitKobo);
        c.setIssuedAt(issuedAt);
        c.setExpiresAt(expiresAt);
        issued.save(c);
    }

    /**
     * Revokes every unexpired certificate of a device the caller has just frozen (and holds the lock on).
     * The device's reserve at this moment caps what the bank refunds a reported owner.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Revocation revokeAll(Device device, RevocationReason reason, String detail) {
        Instant now = clock.instant();
        Revocation r = new Revocation();
        r.setDeviceId(device.getId());
        r.setReason(reason);
        r.setDetail(detail == null ? null : detail.length() > 200 ? detail.substring(0, 200) : detail);
        r.setRevokedAt(now);
        r.setReserveAtRevocationKobo(device.getReservedKobo());
        revocations.save(r);

        for (IssuedCertificate c : issued.findByDeviceIdAndExpiresAtAfter(device.getId(), now)) {
            if (revoked.existsById(c.getSerial())) continue; // revoked by an earlier freeze
            RevokedCertificate rc = new RevokedCertificate();
            rc.setSerial(c.getSerial());
            rc.setRevocationId(r.getId());
            rc.setDeviceId(device.getId());
            rc.setRevokedAt(now);
            rc.setExpiresAt(c.getExpiresAt());
            revoked.save(rc);
        }
        return r;
    }

    /** What every sync response carries: certificates revoked in the last 7 days that haven't expired. */
    @Transactional(readOnly = true)
    public List<RevokedCertificate> currentList() {
        Instant now = clock.instant();
        return revoked.findByRevokedAtAfterAndExpiresAtAfterOrderByRevokedAtDesc(now.minus(LIST_WINDOW), now);
    }

    @Transactional(readOnly = true)
    public Optional<RevokedCertificate> find(long serial) {
        return revoked.findById(serial);
    }
}
