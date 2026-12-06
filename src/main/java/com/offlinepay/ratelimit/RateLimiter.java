package com.offlinepay.ratelimit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * B5: token buckets (Bucket4j). Each key (a user for sync, an IP address for the login
 * endpoints) gets a bucket of N requests that refills at N per minute; an empty bucket means 429.
 *
 * Buckets live in this server's memory. That is right for one Railway instance; several
 * instances would need a shared store such as Redis (Bucket4j supports it).
 */
@Component
public class RateLimiter {

    public enum Limit { SYNC_PER_USER, AUTH_PER_IP }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final int syncPerMinute;
    private final int authPerMinute;

    public RateLimiter(@Value("${ratelimit.sync-per-minute:20}") int syncPerMinute,
                       @Value("${ratelimit.auth-per-minute:30}") int authPerMinute) {
        this.syncPerMinute = syncPerMinute;
        this.authPerMinute = authPerMinute;
    }

    /** Takes one request from the key's bucket. Returns 0 if allowed, else the seconds to wait. */
    public long tryConsume(Limit limit, String key) {
        int perMinute = limit == Limit.SYNC_PER_USER ? syncPerMinute : authPerMinute;
        Bucket bucket = buckets.computeIfAbsent(limit + ":" + key, k -> Bucket.builder()
                .addLimit(Bandwidth.builder().capacity(perMinute).refillGreedy(perMinute, Duration.ofMinutes(1)).build())
                .build());
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
        return probe.isConsumed() ? 0 : Math.max(1, Duration.ofNanos(probe.getNanosToWaitForRefill()).toSeconds());
    }

    /** A full bucket is the same as no bucket, so the map is emptied hourly to keep memory flat. */
    @Scheduled(fixedRate = 60 * 60 * 1000, initialDelay = 60 * 60 * 1000)
    public void forgetIdleBuckets() {
        buckets.entrySet().removeIf(e -> e.getValue().getAvailableTokens() >= Math.max(syncPerMinute, authPerMinute));
    }
}
