package com.offlinepay.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.repository.UserRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Makes a money-moving request safe to retry. The phone sends a fresh random
 * Idempotency-Key header (a UUID) with each load or unload and reuses it only when retrying
 * the same request. If the first attempt went through but its response was lost on a bad
 * network, the retry gets the stored response back instead of moving the money twice.
 *
 * The check and the action run in one transaction, holding the user's row lock, so two
 * copies of the same request arriving together are handled one after the other.
 */
@Service
public class IdempotencyService {

    private static final Pattern KEY_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    /** How long a key is remembered. A retry after this would move the money again. */
    static final Duration KEEP_FOR = Duration.ofHours(24);

    private final IdempotencyRecordRepository records;
    private final UserRepository userRepository;
    private final ObjectMapper json;

    public IdempotencyService(IdempotencyRecordRepository records, UserRepository userRepository, ObjectMapper json) {
        this.records = records;
        this.userRepository = userRepository;
        this.json = json;
    }

    @Transactional
    public <T> T run(String userId, String key, String operation, String fingerprint, Class<T> responseType,
                     Supplier<T> action) {
        if (key == null) {
            return action.get(); // the header is optional; without it the request is simply not protected
        }
        if (!KEY_FORMAT.matcher(key).matches()) {
            throw new ApiException(ErrorCode.INVALID_IDEMPOTENCY_KEY,
                    "Idempotency-Key must be 8-64 letters, digits, '-' or '_' (a UUID works)");
        }

        // Lock the user first: the same lock order as OfflineWalletService (user, then device)
        userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_FOUND, "Account not found"));

        var existing = records.findByUserIdAndIdempotencyKey(userId, key);
        if (existing.isPresent()) {
            IdempotencyRecord r = existing.get();
            if (!r.getOperation().equals(operation) || !r.getRequestFingerprint().equals(fingerprint)) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                        "This Idempotency-Key was already used for a different request");
            }
            return read(r.getResponseJson(), responseType);
        }

        T response = action.get();

        IdempotencyRecord r = new IdempotencyRecord();
        r.setUserId(userId);
        r.setIdempotencyKey(key);
        r.setOperation(operation);
        r.setRequestFingerprint(fingerprint);
        r.setResponseJson(write(response));
        records.save(r);
        return response;
    }

    /** Forget keys older than a day, every hour. */
    @Scheduled(fixedRate = 60 * 60 * 1000, initialDelay = 60 * 1000)
    @Transactional
    public void purgeOldKeys() {
        records.deleteOlderThan(Instant.now().minus(KEEP_FOR));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not store the response", e);
        }
    }

    private <T> T read(String text, Class<T> type) {
        try {
            return json.readValue(text, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not read the stored response", e);
        }
    }
}
