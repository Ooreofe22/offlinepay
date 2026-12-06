package com.offlinepay.ratelimit;

import com.offlinepay.model.User;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * B5: applies RateLimiter to the endpoints an attacker would flood.
 *   - POST /offline/sync: per user (runs after JwtAuthFilter, so the user is known)
 *   - the one-time-code endpoints under /auth: per IP address (the caller isn't logged in yet)
 * Over the limit: 429 with a Retry-After header and the usual {code, message} body.
 *
 * Behind Railway's proxy, getRemoteAddr() is the real caller's address because the prod profile
 * sets server.forward-headers-strategy=native (Tomcat reads X-Forwarded-For from trusted proxies only).
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter limiter;

    public RateLimitFilter(RateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        long waitSeconds = 0;
        if (path.equals("/offline/sync")) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof User user) {
                waitSeconds = limiter.tryConsume(RateLimiter.Limit.SYNC_PER_USER, user.getId());
            }
        } else if (path.startsWith("/auth/") && (path.endsWith("-otp") || path.equals("/auth/refresh"))) {
            waitSeconds = limiter.tryConsume(RateLimiter.Limit.AUTH_PER_IP, request.getRemoteAddr());
        }

        if (waitSeconds > 0) {
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(waitSeconds));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"code\":\"RATE_LIMITED\",\"message\":\"Too many requests - try again in "
                    + waitSeconds + " seconds\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
