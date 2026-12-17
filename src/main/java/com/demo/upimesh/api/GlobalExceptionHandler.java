package com.demo.upimesh.api;
import org.springframework.core.convert.ConversionFailedException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.List;

/**
 * ONE error shape for the whole API (ApiError), with no stack traces, SQL, class names, file paths or
 * crypto detail. Full detail goes to the server log only, tagged with the request id; the client gets
 * the request id so support can find it.
 *
 * Extending ResponseEntityExceptionHandler means Spring's own MVC errors (unparseable JSON, wrong
 * method, unsupported media type, type mismatch, missing header...) are also rendered as ApiError with
 * the right 4xx status instead of falling through to a generic 500.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Object> handleApi(ApiException ex) {
        ErrorCode code = ex.getCode();
        ResponseEntity.BodyBuilder b = ResponseEntity.status(code.httpStatus());
        if (ex.getRetryAfterSeconds() != null) {
            b.header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()));
        }
        return b.body(ApiError.of(code, requestId()));
    }

    /** Bean Validation failures: 422, naming the offending FIELDS only (never the rejected values). */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<String> fields = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField()).distinct().sorted().toList();
        return ResponseEntity.status(ErrorCode.VALIDATION_FAILED.httpStatus())
                .body(ApiError.of(ErrorCode.VALIDATION_FAILED, requestId(), fields));
    }

    /** Every other standard Spring MVC exception funnels through here. */
    @Override
        protected ResponseEntity<Object> handleTypeMismatch(
        org.springframework.beans.TypeMismatchException ex,
       		 HttpHeaders headers,
       		 HttpStatusCode statusCode,
        	 WebRequest request) {

   	 return ResponseEntity.status(ErrorCode.MALFORMED_REQUEST.httpStatus())
            .body(ApiError.of(ErrorCode.MALFORMED_REQUEST, requestId()));
	}	
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        ErrorCode code = ErrorCode.forHttpStatus(statusCode.value());
        return ResponseEntity.status(statusCode.value()).body(ApiError.of(code, requestId()));
    }

    /** Anything unexpected: log everything server-side, tell the client nothing but the request id. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex) {
        log.error("event=unhandled_exception requestId={} errorClass={}", requestId(), ex.getClass().getSimpleName(), ex);
        return ResponseEntity.status(ErrorCode.INTERNAL_ERROR.httpStatus())
                .body(ApiError.of(ErrorCode.INTERNAL_ERROR, requestId()));
    }
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
public ResponseEntity<Object> handleMethodArgumentTypeMismatch(
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException ex) {

    return ResponseEntity.status(ErrorCode.MALFORMED_REQUEST.httpStatus())
            .body(ApiError.of(ErrorCode.MALFORMED_REQUEST, requestId()));
} 
    private static String requestId() {
        return MDC.get(RequestContextFilter.MDC_KEY);
    }
}
