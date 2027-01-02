package com.veteransconnect.exception;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import com.veteransconnect.validation.InvalidField;
import com.veteransconnect.validation.RequestBodyLimits;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    public record ErrorResponse(
            String message,
            int status,
            LocalDateTime timestamp
    ) {}

    @ExceptionHandler(com.veteransconnect.security.AccountLinks.Invalid.class)
    public ResponseEntity<?> invalidLink() {
        return error(400, "Invalid or expired link");
    }

    @ExceptionHandler(com.veteransconnect.security.AccountLinks.Unavailable.class)
    public ResponseEntity<?> unavailableMail() {
        return error(503, "Email delivery is unavailable. Please try again later.");
    }

    @ExceptionHandler(UserNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleUserNotFoundException(
            UserNotFoundException ex) {

        ErrorResponse error = new ErrorResponse(
                "User not found",
                HttpStatus.NOT_FOUND.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
    }

    @ExceptionHandler(DuplicateEmailException.class)
    public ResponseEntity<ErrorResponse> handleDuplicateEmailException(
            DuplicateEmailException ex) {

        ErrorResponse error = new ErrorResponse(
                "Unable to complete registration. Check your details or sign in.",
                HttpStatus.CONFLICT.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.CONFLICT).body(error);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationException(
            MethodArgumentNotValidException ex) {

        Map<String, String> fieldErrors = new HashMap<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            fieldErrors.put(fieldError.getField(), fieldError.getDefaultMessage());
        }

        Map<String, Object> response = new HashMap<>();
        response.put("message", "Validation failed");
        response.put("errors", fieldErrors);
        response.put("status", HttpStatus.BAD_REQUEST.value());
        response.put("timestamp", LocalDateTime.now());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleIllegalArgumentException(
            IllegalArgumentException ex) {

        ErrorResponse error = new ErrorResponse(
                "Invalid request",
                HttpStatus.BAD_REQUEST.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
    }

    @ExceptionHandler(BadCredentialsException.class)
    public ResponseEntity<ErrorResponse> handleBadCredentialsException(
            BadCredentialsException ex) {

        ErrorResponse error = new ErrorResponse(
                "Invalid email or password",
                HttpStatus.UNAUTHORIZED.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleAccessDeniedException(
            AccessDeniedException ex) {

        ErrorResponse error = new ErrorResponse(
                "Access denied",
                HttpStatus.FORBIDDEN.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error);
    }

    @ExceptionHandler(SavedResourceNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleSavedResourceNotFoundException(
            SavedResourceNotFoundException ex) {

        ErrorResponse error = new ErrorResponse(
                "Saved resource not found",
                HttpStatus.NOT_FOUND.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
    }

    @ExceptionHandler(ResourceAlreadySavedException.class)
    public ResponseEntity<ErrorResponse> handleResourceAlreadySavedException(
            ResourceAlreadySavedException ex) {

        ErrorResponse error = new ErrorResponse(
                "Resource already saved",
                HttpStatus.CONFLICT.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.CONFLICT).body(error);
    }

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<String> handleRateLimitExceededException(RateLimitExceededException ex) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.retryAfterSeconds()))
                .body(RateLimitExceededException.BODY);
    }

    @ExceptionHandler(com.veteransconnect.client.GeocodingService.GeocodingException.class)
    public ResponseEntity<ErrorResponse> handleGeocodingException(
            com.veteransconnect.client.GeocodingService.GeocodingException ex) {

        ErrorResponse error = new ErrorResponse(
                "Check the ZIP code and try again.",
                HttpStatus.BAD_REQUEST.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
    }

    @ExceptionHandler(com.veteransconnect.client.GeocodingService.GeocodingServiceUnavailableException.class)
    public ResponseEntity<ErrorResponse> handleGeocodingServiceUnavailableException(
            com.veteransconnect.client.GeocodingService.GeocodingServiceUnavailableException ex) {

        ErrorResponse error = new ErrorResponse(
                "Resource search is temporarily unavailable. Please try again later.",
                HttpStatus.SERVICE_UNAVAILABLE.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(error);
    }

    @ExceptionHandler({
            com.veteransconnect.client.ProviderGate.Unavailable.class,
            com.veteransconnect.client.VaFacilitiesClient.VaFacilitiesConfigurationException.class,
            com.veteransconnect.client.VaFacilitiesClient.VaFacilitiesServiceUnavailableException.class
    })
    public ResponseEntity<ErrorResponse> handleVaFacilitiesException(RuntimeException ex) {

        ErrorResponse error = new ErrorResponse(
                "Resource search is temporarily unavailable. Please try again later.",
                HttpStatus.SERVICE_UNAVAILABLE.value(),
                LocalDateTime.now()
        );

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(error);
    }

    @ExceptionHandler({InvalidField.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<?> invalidParameter(Exception ex) {
        String field = switch (ex) {
            case InvalidField invalid -> invalid.field;
            case MissingServletRequestParameterException missing -> missing.getParameterName();
            case MethodArgumentTypeMismatchException mismatch -> mismatch.getName();
            default -> throw new IllegalStateException();
        };
        return ResponseEntity.badRequest().body(Map.of("message", "Validation failed", "status", 400,
                "errors", Map.of(field, "Check this field.")));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> malformed() {
        return error(400, "Invalid request body");
    }

    @ExceptionHandler(RequestBodyLimits.TooLarge.class)
    public ResponseEntity<?> tooLarge() {
        return error(413, "Request body too large");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> conflict(DataIntegrityViolationException ex) {
        io.micrometer.core.instrument.Metrics.counter("nextsitrep.persistence.integrity").increment();
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation && "23505".equals(violation.getSQLState())) {
                if ("uq_users_email".equals(violation.getConstraintName())) {
                    return error(409, "Unable to complete registration. Check your details or sign in.");
                }
                if ("uq_saved_resource_user_external".equals(violation.getConstraintName())) {
                    return error(409, "Resource already saved");
                }
            }
        }
        return error(500, "Unable to complete request");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> unexpected(Exception ex) {
        if (ex instanceof org.springframework.web.ErrorResponse webError) {
            var headers = new HttpHeaders();
            headers.putAll(webError.getHeaders());
            return ResponseEntity.status(webError.getStatusCode()).headers(headers)
                    .body(new ErrorResponse("Request failed", webError.getStatusCode().value(), LocalDateTime.now()));
        }
        return error(500, "Unable to complete request");
    }

    private ResponseEntity<ErrorResponse> error(int status, String message) {
        return ResponseEntity.status(status).body(new ErrorResponse(message, status, LocalDateTime.now()));
    }
}
