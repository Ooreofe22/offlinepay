package com.offlinepay.exception;

/** A refused request with a stable code; GlobalExceptionHandler turns it into {code, message}. */
public class ApiException extends RuntimeException {

    private final ErrorCode code;

    public ApiException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
