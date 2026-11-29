package com.offlinepay.config;

import com.offlinepay.admin.AdminKeyFilter;
import com.offlinepay.ratelimit.RateLimitFilter;
import com.offlinepay.ratelimit.RateLimiter;
import com.offlinepay.security.JwtAuthFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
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
    private final RateLimiter rateLimiter;
    private final String adminApiKey;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter, RateLimiter rateLimiter, @Value("${admin.api-key}") String adminApiKey) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.rateLimiter = rateLimiter;
        this.adminApiKey = adminApiKey;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // a 401 (not 403) with the usual {code, message} body when the JWT is missing or expired
                .exceptionHandling(e -> e.authenticationEntryPoint((request, response, ex) -> {
                    response.setStatus(HttpStatus.UNAUTHORIZED.value());
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"Log in again - your session has expired\"}");
                }))
                .authorizeHttpRequests(auth -> auth
                        // /admin/** is checked by AdminKeyFilter below
                        .requestMatchers("/auth/**", "/admin/**", "/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/portal", "/portal/**", "/offline/bank-public-key").permitAll()
                        // everything else (wallet, devices, sync, payments) needs a valid JWT
                        .anyRequest().authenticated())
                .addFilterBefore(new AdminKeyFilter(adminApiKey), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class)
                // B5: after the JWT filter, so per-user limits know who is calling
                .addFilterAfter(new RateLimitFilter(rateLimiter), JwtAuthFilter.class);
        return http.build();
    }
}
