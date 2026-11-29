package com.offlinepay.auth;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.Map;

/**
 * Sends real OTP emails via the Resend API (https://resend.com). Active only
 * under the prod profile so dev and test never send real emails.
 *
 * Required env vars:
 *   RESEND_API_KEY   - Resend API key
 *   RESEND_FROM      - verified sender, e.g. "Owo <auth@yourdomain.com>"
 */
@Service
@Profile("prod")
public class ResendEmailService implements EmailService {

    private static final Logger log = LoggerFactory.getLogger(ResendEmailService.class);
    private static final String RESEND_API_URL = "https://api.resend.com/emails";

    private final RestClient restClient;
    private final String apiKey;
    private final String from;

    public ResendEmailService(
            @Value("${resend.api-key}") String apiKey,
            @Value("${resend.from}") String from) {
        this.apiKey = apiKey;
        this.from = from;

        SimpleClientHttpRequestFactory timeouts = new SimpleClientHttpRequestFactory();
        timeouts.setConnectTimeout(5_000);
        timeouts.setReadTimeout(10_000);
        this.restClient = RestClient.builder().requestFactory(timeouts).build();
    }

    @Override
    public void sendOtp(String email, String code) {
        String html = "<div style=\"font-family:sans-serif;padding:24px\">"
                + "<p>Your Owo verification code is:</p>"
                + "<p style=\"font-size:32px;font-weight:700;letter-spacing:4px\">" + code + "</p>"
                + "<p style=\"color:#66736c;font-size:13px\">This code expires in 5 minutes. "
                + "If you didn't request this, you can ignore this email.</p>"
                + "</div>";

        try {
            restClient.post()
                    .uri(RESEND_API_URL)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + apiKey)
                    .body(Map.of(
                            "from", from,
                            "to", email,
                            "subject", "Your Owo verification code",
                            "html", html))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.error("Failed to send OTP email via Resend to {}", email, e);
            throw new ApiException(ErrorCode.EMAIL_SEND_FAILED, "Could not send the verification email. Please try again.");
        }
    }
}
