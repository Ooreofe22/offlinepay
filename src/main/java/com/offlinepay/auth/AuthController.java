package com.offlinepay.auth;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.OtpPurpose;
import com.offlinepay.model.User;
import com.offlinepay.offline.service.Money;
import com.offlinepay.repository.UserRepository;
import com.offlinepay.security.JwtService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/auth")
public class AuthController {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern BVN_PATTERN = Pattern.compile("^\\d{11}$");

    private final OtpService otpService;
    private final SessionService sessionService;
    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final LedgerService ledger;
    private final long signupBonusKobo;

    public AuthController(OtpService otpService, SessionService sessionService, JwtService jwtService,
                          UserRepository userRepository, LedgerService ledger,
                          @Value("${wallet.signup-bonus:50000}") BigDecimal signupBonusNaira) {
        this.otpService = otpService;
        this.sessionService = sessionService;
        this.jwtService = jwtService;
        this.userRepository = userRepository;
        this.ledger = ledger;
        this.signupBonusKobo = Money.toKobo(signupBonusNaira);
    }

    // Signup — single screen collects email + display name (BVN optional). This sends
    // the OTP; nothing is persisted until verify-otp succeeds, so a wrong/unverified
    // email never leaves a half-created account behind.
    @PostMapping("/signup/request-otp")
    public Map<String, String> requestSignupOtp(@RequestBody Map<String, String> body) {
        String email = normalizeEmail(body.get("email"));
        validateDisplayName(body.get("displayName"));
        validateOptionalBvn(body.get("bvn"));
        requireNewEmail(email);
        otpService.generateAndSend(email, OtpPurpose.SIGNUP);
        return Map.of("message", "OTP sent");
    }

    // Signup — verify OTP. This is the ONE step that finishes signup:
    // verifies the code, creates the user, credits the test-naira bonus
    // through the ledger, and issues tokens.
    @PostMapping("/signup/verify-otp")
    @Transactional
    public Map<String, Object> verifySignupOtp(@RequestBody Map<String, String> body,
                                               @RequestHeader(value = "User-Agent", required = false) String userAgent) {
        String email = normalizeEmail(body.get("email"));
        String displayName = validateDisplayName(body.get("displayName"));
        String bvn = validateOptionalBvn(body.get("bvn"));

        if (!otpService.verify(email, OtpPurpose.SIGNUP, body.get("otp"))) {
            throw new ApiException(ErrorCode.INVALID_CODE, "That code is not right");
        }
        requireNewEmail(email);

        User user = new User();
        user.setEmail(email);
        user.setDisplayName(displayName);
        user.setBvn(bvn);
        userRepository.save(user);
        ledger.creditSignupBonus(user, signupBonusKobo);
        userRepository.save(user);

        return issueTokens(user, userAgent);
    }

    // Login - email screen, sends OTP
    @PostMapping("/login/request-otp")
    public Map<String, String> requestLoginOtp(@RequestBody Map<String, String> body) {
        String email = normalizeEmail(body.get("email"));
        if (!userRepository.existsByEmail(email)) {
            throw new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "No account found for this email");
        }
        otpService.generateAndSend(email, OtpPurpose.LOGIN);
        return Map.of("message", "OTP sent");
    }

    // Login - OTP screen, issues new tokens
    @PostMapping("/login/verify-otp")
    @Transactional
    public Map<String, Object> verifyLoginOtp(@RequestBody Map<String, String> body,
                                              @RequestHeader(value = "User-Agent", required = false) String userAgent) {
        String email = normalizeEmail(body.get("email"));
        if (!otpService.verify(email, OtpPurpose.LOGIN, body.get("otp"))) {
            throw new ApiException(ErrorCode.INVALID_CODE, "That code is not right");
        }
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "No account found for this email"));
        return issueTokens(user, userAgent);
    }

    @PostMapping("/refresh")
    public Map<String, String> refresh(@RequestBody Map<String, String> body) {
        var session = sessionService.validateRefreshToken(body.get("refreshToken"));
        return Map.of("accessToken", jwtService.issueAccessToken(session.getUser()));
    }

    @PostMapping("/logout")
    public void logout(@RequestBody Map<String, String> body) {
        sessionService.revoke(body.get("refreshToken"));
    }

    private Map<String, Object> issueTokens(User user, String deviceInfo) {
        String accessToken = jwtService.issueAccessToken(user);
        String refreshToken = sessionService.issueSession(user, deviceInfo);
        return Map.of(
                "accessToken", accessToken,
                "refreshToken", refreshToken,
                "userId", user.getId(),
                "email", user.getEmail(),
                "displayName", user.getDisplayName(),
                "balance", Money.toNaira(user.getBalanceKobo()));
    }

    private void requireNewEmail(String email) {
        if (userRepository.existsByEmail(email)) {
            throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED, "Email already registered - log in instead");
        }
    }

    private String validateDisplayName(String raw) {
        if (raw == null || raw.trim().isEmpty() || raw.trim().length() > 30) {
            throw new ApiException(ErrorCode.INVALID_DISPLAY_NAME, "Display name is required (max 30 characters)");
        }
        return raw.trim();
    }

    private String validateOptionalBvn(String bvn) {
        if (bvn == null || bvn.isBlank()) return null;
        if (!BVN_PATTERN.matcher(bvn).matches()) {
            throw new ApiException(ErrorCode.INVALID_BVN, "BVN must be 11 digits");
        }
        return bvn;
    }

    private String normalizeEmail(String rawEmail) {
        if (rawEmail == null || !EMAIL_PATTERN.matcher(rawEmail.trim()).matches()) {
            throw new ApiException(ErrorCode.INVALID_EMAIL, "Enter a valid email address");
        }
        return rawEmail.trim().toLowerCase();
    }
}
