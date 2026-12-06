package com.offlinepay.auth;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.model.OtpCode;
import com.offlinepay.model.OtpPurpose;
import com.offlinepay.repository.OtpCodeRepository;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Service
public class OtpService {

    private final OtpCodeRepository otpRepository;
    private final EmailService emailService;

    private static final int EXPIRY_MINUTES = 5;
    private static final int RESEND_COOLDOWN_SECONDS = 59;
    private static final int MAX_ATTEMPTS = 5;

    public OtpService(OtpCodeRepository otpRepository, EmailService emailService) {
        this.otpRepository = otpRepository;
        this.emailService = emailService;
    }

    @Transactional
    public void generateAndSend(String email, OtpPurpose purpose) {
        otpRepository.findTopByEmailAndPurposeOrderByCreatedAtDesc(email, purpose)
                .filter(last -> Duration.between(last.getCreatedAt(), Instant.now()).getSeconds() < RESEND_COOLDOWN_SECONDS)
                .ifPresent(last -> {
                    throw new ApiException(ErrorCode.CODE_REQUESTED_TOO_SOON, "Please wait a minute before requesting another code");
                });

        String code = generateSixDigitCode();

        OtpCode otp = new OtpCode();
        otp.setEmail(email);
        otp.setCodeHash(hash(code));
        otp.setPurpose(purpose);
        otp.setExpiresAt(Instant.now().plus(EXPIRY_MINUTES, ChronoUnit.MINUTES));
        otpRepository.save(otp);

        emailService.sendOtp(email, code);
    }

    /**
     * Returns false for a wrong code and counts the attempt; throws when no code can be checked at all.
     * Runs in its own transaction so the attempt count is saved even when the caller then fails
     * and rolls back. Otherwise a wrong guess would never count, and the 5-attempt limit would not hold.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean verify(String email, OtpPurpose purpose, String submittedCode) {
        OtpCode otp = otpRepository.findTopByEmailAndPurposeAndConsumedFalseOrderByCreatedAtDesc(email, purpose)
                .orElseThrow(() -> new ApiException(ErrorCode.NO_ACTIVE_CODE, "No active code for this email - request a new one"));

        if (Instant.now().isAfter(otp.getExpiresAt())) {
            throw new ApiException(ErrorCode.CODE_EXPIRED, "Code expired - request a new one");
        }
        if (otp.getAttempts() >= MAX_ATTEMPTS) {
            throw new ApiException(ErrorCode.TOO_MANY_ATTEMPTS, "Too many attempts - request a new code");
        }

        otp.setAttempts(otp.getAttempts() + 1);

        boolean matches = submittedCode != null && hash(submittedCode).equals(otp.getCodeHash());
        if (matches) {
            otp.setConsumed(true);
        }
        otpRepository.save(otp);
        return matches;
    }

    private String generateSixDigitCode() {
        return String.valueOf(100000 + new SecureRandom().nextInt(900000));
    }

    private String hash(String code) {
        return DigestUtils.sha256Hex(code);
    }
}
