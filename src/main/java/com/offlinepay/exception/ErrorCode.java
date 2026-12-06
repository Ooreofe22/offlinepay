package com.offlinepay.exception;

import org.springframework.http.HttpStatus;

/**
 * Stable error codes the Flutter app can switch on. The message beside each code is for
 * people and may change; the code never changes once the app depends on it.
 * Settlement rejections are not here: they are per-token results (SecurityEventType).
 */
public enum ErrorCode {
    // 400: the request itself is wrong
    INVALID_REQUEST(HttpStatus.BAD_REQUEST),
    INVALID_EMAIL(HttpStatus.BAD_REQUEST),
    INVALID_DISPLAY_NAME(HttpStatus.BAD_REQUEST),
    INVALID_BVN(HttpStatus.BAD_REQUEST),
    INVALID_AMOUNT(HttpStatus.BAD_REQUEST),
    INVALID_PUBLIC_KEY(HttpStatus.BAD_REQUEST),
    INVALID_IDEMPOTENCY_KEY(HttpStatus.BAD_REQUEST),
    INVALID_ATTESTATION(HttpStatus.BAD_REQUEST),

    // 401: not who you say you are
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED),
    INVALID_CODE(HttpStatus.UNAUTHORIZED),
    SESSION_INVALID(HttpStatus.UNAUTHORIZED),

    // 403: logged in, but this isn't yours
    FORBIDDEN(HttpStatus.FORBIDDEN),

    // 404
    NOT_FOUND(HttpStatus.NOT_FOUND),
    ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND),
    DEVICE_NOT_FOUND(HttpStatus.NOT_FOUND),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND),

    // 409: valid request, but the current state refuses it
    EMAIL_ALREADY_REGISTERED(HttpStatus.CONFLICT),
    CODE_REQUESTED_TOO_SOON(HttpStatus.CONFLICT),
    NO_ACTIVE_CODE(HttpStatus.CONFLICT),
    CODE_EXPIRED(HttpStatus.CONFLICT),
    TOO_MANY_ATTEMPTS(HttpStatus.CONFLICT),
    ACCOUNT_NOT_ACTIVE(HttpStatus.CONFLICT),
    NO_DEVICE(HttpStatus.CONFLICT),
    DEVICE_FROZEN(HttpStatus.CONFLICT),
    WALLET_NOT_EMPTY(HttpStatus.CONFLICT),
    WALLET_LIMIT_EXCEEDED(HttpStatus.CONFLICT),
    INSUFFICIENT_BALANCE(HttpStatus.CONFLICT),
    OFFLINE_BALANCE_TOO_LOW(HttpStatus.CONFLICT),
    OFFLINE_WALLET_EMPTY(HttpStatus.CONFLICT),
    DEVICE_NOT_ACTIVE(HttpStatus.CONFLICT),
    DEVICE_NOT_FROZEN(HttpStatus.CONFLICT),
    DEVICE_NOT_TRUSTED(HttpStatus.CONFLICT),

    // 422: an Idempotency-Key was reused for a different request
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_ENTITY),

    // 429: too many requests; wait for the number of seconds in the Retry-After header (B5)
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),

    // 5xx
    EMAIL_SEND_FAILED(HttpStatus.BAD_GATEWAY),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
