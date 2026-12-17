package com.demo.upimesh.api;

import java.time.Instant;
import java.util.List;

/** The one error body shape returned by every failing API call. */
public record ApiError(String timestamp, int status, String code, String message,
                       String requestId, List<String> details) {

    public static ApiError of(ErrorCode code, String requestId) {
        return new ApiError(Instant.now().toString(), code.httpStatus(), code.name(),
                code.defaultMessage(), requestId, List.of());
    }

    public static ApiError of(ErrorCode code, String requestId, List<String> details) {
        return new ApiError(Instant.now().toString(), code.httpStatus(), code.name(),
                code.defaultMessage(), requestId, details);
    }
}
