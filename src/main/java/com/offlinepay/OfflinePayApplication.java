package com.offlinepay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

// The default in-memory user is excluded: logins use email OTP + JWT, never a username/password.
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableScheduling
public class OfflinePayApplication {
    public static void main(String[] args) {
        SpringApplication.run(OfflinePayApplication.class, args);
    }
}
