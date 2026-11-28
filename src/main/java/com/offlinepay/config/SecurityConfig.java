package com.offlinepay.config;

import com.offlinepay.admin.AdminKeyFilter;
import com.offlinepay.security.JwtAuthFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Three kinds of caller:
 *   - the phone app: JWT bearer token (JwtAuthFilter)
 *   - the admin portal: X-Admin-Key header on /admin/** (AdminKeyFilter)
 *   - anyone: sign-up/login, the bank's public key, and the portal's static files
 * No CORS setup: the portal is served from this same server and the phone app is not a browser.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    private final String adminApiKey;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter, @Value("${admin.api-key}") String adminApiKey) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.adminApiKey = adminApiKey;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // return a clean 401 (not 403) when the JWT is missing or expired
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .authorizeHttpRequests(auth -> auth
                        // /admin/** is checked by AdminKeyFilter below
                        .requestMatchers("/auth/**", "/admin/**", "/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/portal", "/portal/**", "/offline/bank-public-key").permitAll()
                        // everything else (wallet, devices, sync, payments) needs a valid JWT
                        .anyRequest().authenticated())
                .addFilterBefore(new AdminKeyFilter(adminApiKey), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
