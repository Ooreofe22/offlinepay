package com.offlinepay.offline.service;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.model.UserStatus;
import com.offlinepay.offline.crypto.EcKeys;
import com.offlinepay.offline.model.Device;
import com.offlinepay.offline.model.DeviceStatus;
import com.offlinepay.offline.model.HardwareLevel;
import com.offlinepay.offline.model.RevocationReason;
import com.offlinepay.offline.protocol.PayerCertificate;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Everything the phone does with the bank while ONLINE:
 * register its key, load/unload the offline wallet, renew its certificate, and freeze a lost phone.
 */
@Service
public class OfflineWalletService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DeviceRepository deviceRepository;
    private final UserRepository userRepository;
    private final BankKeyService bankKeyService;
    private final LedgerService ledger;
    private final RevocationService revocations;
    private final AttestationService attestation;
    private final Clock clock;
    private final long strongboxLimitKobo;
    private final long teeLimitKobo;
    private final long unverifiedLimitKobo;
    private final int certificateValidityDays;

    public OfflineWalletService(DeviceRepository deviceRepository, UserRepository userRepository,
                                BankKeyService bankKeyService, LedgerService ledger, RevocationService revocations,
                                AttestationService attestation, Clock clock,
                                @Value("${offline.limits.strongbox:20000}") BigDecimal strongboxLimitNaira,
                                @Value("${offline.limits.tee:10000}") BigDecimal teeLimitNaira,
                                @Value("${offline.limits.unverified:0}") BigDecimal unverifiedLimitNaira,
                                @Value("${offline.certificate-validity-days:7}") int certificateValidityDays) {
        this.deviceRepository = deviceRepository;
        this.userRepository = userRepository;
        this.bankKeyService = bankKeyService;
        this.ledger = ledger;
        this.revocations = revocations;
        this.attestation = attestation;
        this.clock = clock;
        this.strongboxLimitKobo = Money.toKobo(strongboxLimitNaira);
        this.teeLimitKobo = Money.toKobo(teeLimitNaira);
        this.unverifiedLimitKobo = Money.toKobo(unverifiedLimitNaira);
        this.certificateValidityDays = certificateValidityDays;
    }

    /**
     * B4: the most a device may hold offline, by where its key lives. A key in software (or on a
     * rooted phone) gets no offline wallet at all: anyone with the phone could copy the key out.
     */
    public long limitFor(Device device) {
        return switch (device.getHardwareLevel()) {
            case STRONGBOX -> strongboxLimitKobo;
            case TEE -> teeLimitKobo;
            case UNVERIFIED -> unverifiedLimitKobo;
            case SOFTWARE -> 0;
        };
    }

    public String attestationChallenge(String userId) {
        return attestation.newChallenge(userId);
    }

    /**
     * Registers the phone's public key. One active device per user: a new registration
     * revokes the old one, but only once its offline wallet is empty, so reserved money
     * is never stranded on a lost key. The attestation evidence sets the hardware level (B4).
     */
    @Transactional
    public Device registerDevice(String userId, byte[] publicKey, String label, AttestationService.Evidence evidence) {
        User user = activeUser(userId);
        byte[] raw;
        try {
            raw = EcKeys.normalizeToRaw(publicKey);
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.INVALID_PUBLIC_KEY, e.getMessage());
        }
        HardwareLevel level = attestation.levelOf(userId, raw, evidence);

        deviceRepository.findFirstByUserAndStatusInOrderByCreatedAtDesc(user,
                List.of(DeviceStatus.ACTIVE, DeviceStatus.FROZEN)).ifPresent(existing -> {
            if (existing.getStatus() == DeviceStatus.FROZEN) {
                throw new ApiException(ErrorCode.DEVICE_FROZEN, "Your current device is frozen for review - contact support");
            }
            if (existing.getReservedKobo() > 0) {
                throw new ApiException(ErrorCode.WALLET_NOT_EMPTY, "Unload your offline wallet on your current device first");
            }
            existing.setStatus(DeviceStatus.REVOKED);
            existing.setUpdatedAt(Instant.now());
            deviceRepository.save(existing);
        });

        Device device = new Device();
        device.setId(newDeviceId());
        device.setUser(user);
        device.setPublicKey(raw);
        device.setLabel(label);
        device.setHardwareLevel(level);
        return deviceRepository.save(device);
    }

    /** Without attestation evidence (tests, emulators): the device registers as UNVERIFIED. */
    @Transactional
    public Device registerDevice(String userId, byte[] publicKey, String label) {
        return registerDevice(userId, publicKey, label, null);
    }

    public Device currentDevice(String userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "Account not found"));
        return deviceRepository.findFirstByUserAndStatusInOrderByCreatedAtDesc(user,
                        List.of(DeviceStatus.ACTIVE, DeviceStatus.FROZEN))
                .orElseThrow(() -> new ApiException(ErrorCode.NO_DEVICE, "No device registered - register this phone first"));
    }

    /**
     * Moves money from the main balance into the offline wallet and issues a fresh certificate.
     * Only the main balance can be loaded: money the bank is holding (B3) can't.
     */
    @Transactional
    public LoadResult load(String userId, BigDecimal amountNaira) {
        long amount = positiveKobo(amountNaira);
        User user = lockedUser(userId);
        requireActive(user);
        Device device = lockedActiveDevice(user);
        long limit = requireTrusted(device);

        if (device.getReservedKobo() + amount > limit) {
            throw new ApiException(ErrorCode.WALLET_LIMIT_EXCEEDED, "This phone's offline limit is ₦" + Money.toNaira(limit)
                    + " - you can add at most ₦" + Money.toNaira(Math.max(0, limit - device.getReservedKobo())));
        }
        if (user.getBalanceKobo() < amount) {
            throw new ApiException(ErrorCode.INSUFFICIENT_BALANCE, user.getHeldKobo() > 0
                    ? "Insufficient balance - ₦" + Money.toNaira(user.getHeldKobo()) + " is held for review and can't be used yet"
                    : "Insufficient balance");
        }

        ledger.loadOfflineWallet(user, device, amount);
        PayerCertificate cert = issueCertificate(user, device);
        userRepository.save(user);
        deviceRepository.save(device);
        return new LoadResult(device, user.getBalanceKobo(), user.getHeldKobo(), cert);
    }

    /**
     * Moves unspent offline money back to the main balance.
     * The phone must sync all its outgoing payments first; if it later turns out it had
     * spent more than it claimed, settlement recovers the difference from the main balance
     * and freezes the device (see SettlementService).
     */
    @Transactional
    public LoadResult unload(String userId, BigDecimal amountNaira) {
        long amount = positiveKobo(amountNaira);
        User user = lockedUser(userId);
        requireActive(user);
        Device device = lockedActiveDevice(user);

        if (amount > device.getReservedKobo()) {
            throw new ApiException(ErrorCode.OFFLINE_BALANCE_TOO_LOW,
                    "Only ₦" + Money.toNaira(device.getReservedKobo()) + " is in your offline wallet");
        }
        ledger.unloadOfflineWallet(user, device, amount);

        PayerCertificate cert = device.getReservedKobo() > 0 && limitFor(device) > 0 ? issueCertificate(user, device) : null;
        if (cert == null) {
            device.setCurrentCertificateSerial(null);
            device.setCertificateExpiresAt(null);
        }
        userRepository.save(user);
        deviceRepository.save(device);
        return new LoadResult(device, user.getBalanceKobo(), user.getHeldKobo(), cert);
    }

    /** Re-issues the certificate with a fresh expiry date. */
    @Transactional
    public PayerCertificate renewCertificate(String userId) {
        User user = activeUser(userId);
        Device device = lockedActiveDevice(user);
        requireTrusted(device);
        if (device.getReservedKobo() <= 0) {
            throw new ApiException(ErrorCode.OFFLINE_WALLET_EMPTY, "Load your offline wallet first");
        }
        PayerCertificate cert = issueCertificate(user, device);
        deviceRepository.save(device);
        return cert;
    }

    /**
     * The owner freezes their own phone, e.g. from a new phone after the old one was stolen (B2).
     * Revokes its certificates; the liability rule then refunds the owner for payments signed after now.
     */
    @Transactional
    public Device freezeOwnDevice(String userId, long deviceId) {
        Device d = lockedDevice(deviceId);
        if (!d.getUser().getId().equals(userId)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "That device is not yours");
        }
        return freeze(d, "Reported stolen or lost by the owner", RevocationReason.REPORTED_STOLEN);
    }

    /** The bank freezes a device (admin portal). reportedStolen = the owner called the bank about a theft. */
    @Transactional
    public Device freezeDevice(long deviceId, String reason, boolean reportedStolen) {
        return freeze(lockedDevice(deviceId), reason,
                reportedStolen ? RevocationReason.REPORTED_STOLEN : RevocationReason.FROZEN_BY_BANK);
    }

    private Device freeze(Device d, String reason, RevocationReason why) {
        if (d.getStatus() != DeviceStatus.ACTIVE) {
            throw new ApiException(ErrorCode.DEVICE_NOT_ACTIVE, "Only an active device can be frozen");
        }
        d.setStatus(DeviceStatus.FROZEN);
        d.setFrozenReason(reason);
        d.setFrozenAt(clock.instant());
        d.setUpdatedAt(clock.instant());
        revocations.revokeAll(d, why, reason);
        return deviceRepository.save(d);
    }

    /**
     * Lifts a freeze after review (e.g. the double-spend was a genuine app bug). Revoked certificates
     * stay revoked: the phone gets a new one at its next load or renewal.
     */
    @Transactional
    public Device unfreezeDevice(long deviceId) {
        Device d = lockedDevice(deviceId);
        if (d.getStatus() != DeviceStatus.FROZEN) {
            throw new ApiException(ErrorCode.DEVICE_NOT_FROZEN, "Device is not frozen");
        }
        d.setStatus(DeviceStatus.ACTIVE);
        d.setFrozenReason(null);
        d.setFrozenAt(null);
        d.setUpdatedAt(Instant.now());
        return deviceRepository.save(d);
    }

    /**
     * The certificate's limit equals what the bank actually holds for this device, so a
     * receiver can refuse any single payment larger than the money backing it.
     * Every certificate is recorded so that a freeze can revoke it (B2).
     */
    private PayerCertificate issueCertificate(User user, Device device) {
        Instant now = clock.instant();
        Instant expires = now.plus(certificateValidityDays, ChronoUnit.DAYS);
        long serial = Math.abs(RANDOM.nextLong());
        PayerCertificate cert = PayerCertificate.issue(serial, device.getId(), device.getPublicKey(),
                device.getReservedKobo(), now.getEpochSecond(), expires.getEpochSecond(),
                user.getDisplayName(), bankKeyService.privateKey());
        revocations.recordIssued(serial, device.getId(), device.getReservedKobo(),
                Instant.ofEpochSecond(now.getEpochSecond()), Instant.ofEpochSecond(expires.getEpochSecond()));
        device.setCurrentCertificateSerial(serial);
        device.setCertificateExpiresAt(expires);
        device.setUpdatedAt(now);
        return cert;
    }

    private long requireTrusted(Device device) {
        long limit = limitFor(device);
        if (limit <= 0) {
            throw new ApiException(ErrorCode.DEVICE_NOT_TRUSTED, "This phone can't hold an offline wallet: its key is not in "
                    + "secure hardware (" + device.getHardwareLevel() + "). You can still pay online.");
        }
        return limit;
    }

    private Device lockedActiveDevice(User user) {
        Device device = deviceRepository.findCurrentForUpdate(user, List.of(DeviceStatus.ACTIVE, DeviceStatus.FROZEN))
                .stream().findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.NO_DEVICE, "No device registered - register this phone first"));
        if (device.getStatus() == DeviceStatus.FROZEN) {
            throw new ApiException(ErrorCode.DEVICE_FROZEN, "This device is frozen for review: " + device.getFrozenReason());
        }
        return device;
    }

    private Device lockedDevice(long deviceId) {
        return deviceRepository.findByIdForUpdate(deviceId)
                .orElseThrow(() -> new ApiException(ErrorCode.DEVICE_NOT_FOUND, "Device not found"));
    }

    private User lockedUser(String userId) {
        return userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "Account not found"));
    }

    private User activeUser(String userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "Account not found"));
        requireActive(user);
        return user;
    }

    private static void requireActive(User user) {
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new ApiException(ErrorCode.ACCOUNT_NOT_ACTIVE, "Account is suspended - contact support");
        }
    }

    private static long positiveKobo(BigDecimal naira) {
        if (naira == null) throw new ApiException(ErrorCode.INVALID_AMOUNT, "amount is required");
        long kobo;
        try {
            kobo = Money.toKobo(naira);
        } catch (ArithmeticException e) {
            throw new ApiException(ErrorCode.INVALID_AMOUNT, "Amount can have at most 2 decimal places");
        }
        if (kobo <= 0) throw new ApiException(ErrorCode.INVALID_AMOUNT, "Amount must be positive");
        return kobo;
    }

    private long newDeviceId() {
        long id;
        do {
            id = RANDOM.nextLong() & Long.MAX_VALUE;
        } while (id == 0 || deviceRepository.existsById(id));
        return id;
    }

    public record LoadResult(Device device, long mainBalanceKobo, long heldKobo, PayerCertificate certificate) {}
}
