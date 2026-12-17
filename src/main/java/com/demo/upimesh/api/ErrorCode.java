package com.demo.upimesh.api;

/** Stable, client-facing error codes. Messages are deliberately generic: no internals, no secrets. */
public enum ErrorCode {
    MALFORMED_REQUEST(400, "The request could not be parsed."),
    INVALID_PACKET(400, "The packet could not be decrypted."),
    UNAUTHORIZED(401, "Authentication is required or was invalid."),
    INVALID_SIGNATURE(401, "Signature verification failed."),
    NOT_FOUND(404, "Resource not found."),
    METHOD_NOT_ALLOWED(405, "HTTP method not allowed."),
    IDEMPOTENCY_CONFLICT(409, "This payment identifier was already used with different content."),
    UNSUPPORTED_MEDIA_TYPE(415, "Unsupported media type."),
    VALIDATION_FAILED(422, "Request validation failed."),
    MALFORMED_PAYLOAD(422, "The payment payload is malformed."),
    INVALID_PAYMENT(422, "The payment is not valid."),
    STALE_PACKET(422, "The packet is too old."),
    FUTURE_DATED(422, "The packet timestamp is in the future."),
    RATE_LIMITED(429, "Too many requests. Please retry later."),
    INTERNAL_ERROR(500, "An unexpected error occurred."),
    TEMPORARILY_UNAVAILABLE(503, "The service is temporarily busy. Retrying the same request is safe.");

    private final int httpStatus;
    private final String defaultMessage;

    ErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    public int httpStatus() { return httpStatus; }
    public String defaultMessage() { return defaultMessage; }

    public static ErrorCode forHttpStatus(int status) {
        for (ErrorCode c : values()) if (c.httpStatus == status) return c;
        return status >= 500 ? INTERNAL_ERROR : MALFORMED_REQUEST;
    }
}
