package com.offlinepay.config;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Refuses to start the deployed server with weak or default secrets.
 * Better to fail at deploy time than to run on the internet with "changeme-admin-key".
 */
@Component
@Profile("prod")
public class ProductionSettingsCheck {

    @Value("${jwt.secret:}")
    private String jwtSecret;

    @Value("${admin.api-key:}")
    private String adminApiKey;

    @PostConstruct
    void check() {
        if (jwtSecret.length() < 32) {
            throw new IllegalStateException("JWT_SECRET must be set to at least 32 characters");
        }
        if (adminApiKey.length() < 24 || adminApiKey.startsWith("changeme")) {
            throw new IllegalStateException("ADMIN_API_KEY must be set to a random value of at least 24 characters");
        }
    }
}
