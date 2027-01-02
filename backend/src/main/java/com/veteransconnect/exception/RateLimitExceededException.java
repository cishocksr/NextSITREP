package com.veteransconnect.exception;

public class RateLimitExceededException extends RuntimeException {
    public static final String BODY =
            "{\"message\":\"Too many requests. Please wait and try again.\",\"status\":429}";
    private final long retryAfterSeconds;

    public RateLimitExceededException(String message) {
        this(message, 60);
    }

    public RateLimitExceededException(long retryAfterSeconds) {
        this("Too many requests. Please wait and try again.", retryAfterSeconds);
    }

    public RateLimitExceededException(String message, long retryAfterSeconds) {
        super(message, null, false, false);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long retryAfterSeconds() { return retryAfterSeconds; }
}
