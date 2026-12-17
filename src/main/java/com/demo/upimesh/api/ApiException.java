package com.demo.upimesh.api;

/** Thrown for expected, client-attributable failures. Carries only a code - never internal detail. */
public class ApiException extends RuntimeException {
    private final ErrorCode code;
    private final Long retryAfterSeconds;

    public ApiException(ErrorCode code) {
        this(code, null);
    }

    public ApiException(ErrorCode code, Long retryAfterSeconds) {
        super(code.defaultMessage(), null, false, false); // no stack trace: control-flow exception
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public ErrorCode getCode() { return code; }
    public Long getRetryAfterSeconds() { return retryAfterSeconds; }
}
