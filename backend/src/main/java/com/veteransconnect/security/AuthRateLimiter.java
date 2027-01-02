package com.veteransconnect.security;

import com.veteransconnect.exception.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.function.LongSupplier;

/** Count validated attempts before lookup, regardless of whether the submitted identity exists. */
@Service
public class AuthRateLimiter {
    private final AdmissionWindow delivery = new AdmissionWindow("delivery",
            new AdmissionWindow.Limits(240, 10, 3, 1, 1), 900000, () -> System.nanoTime() / 1_000_000);
    private final AdmissionWindow login;
    private final AdmissionWindow register;

    @Autowired
    public AuthRateLimiter(
            @Value("${security.auth-rate-limit.max-attempts:10}") int maxAttempts,
            @Value("${security.auth-rate-limit.window-ms:900000}") long windowMs,
            @Value("${security.auth-rate-limit.login-client:30}") int loginClient,
            @Value("${security.auth-rate-limit.register-client:12}") int registerClient,
            @Value("${security.auth-rate-limit.total:1200}") int total) {
        this(maxAttempts, windowMs, loginClient, registerClient, total, () -> System.nanoTime() / 1_000_000);
    }

    AuthRateLimiter(int maxAttempts, long windowMs, Clock clock) {
        this(maxAttempts, windowMs, 30, 12, 1200, clock::millis);
    }

    AuthRateLimiter(int maxAttempts, long windowMs, int loginClient, int registerClient, int total, LongSupplier ticker) {
        login = new AdmissionWindow("login", new AdmissionWindow.Limits(total, loginClient, maxAttempts, 1, 1),
                windowMs, ticker);
        register = new AdmissionWindow("register", new AdmissionWindow.Limits(total, registerClient, maxAttempts, 1, 1),
                windowMs, ticker);
    }

    public void checkAllowed(HttpServletRequest request, String endpoint, String email) {
        AdmissionWindow window = switch (endpoint) {
            case "login" -> login;
            case "register" -> register;
            case "delivery" -> delivery;
            default -> throw new IllegalArgumentException("Unknown authentication operation");
        };
        try {
            window.record(AdmissionFilter.client(request), AdmissionFilter.identity(email));
        } catch (RateLimitExceededException limited) {
            throw new RateLimitExceededException("Too many authentication attempts. Please wait and try again.",
                    limited.retryAfterSeconds());
        }
    }
}
