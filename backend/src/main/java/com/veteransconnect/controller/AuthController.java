package com.veteransconnect.controller;

import com.veteransconnect.dto.AuthResponse;
import com.veteransconnect.dto.LoginRequest;
import com.veteransconnect.dto.UserRegistrationRequest;
import com.veteransconnect.dto.UserResponse;
import com.veteransconnect.security.AuthRateLimiter;
import com.veteransconnect.security.AccountLinks;
import com.veteransconnect.validation.BcryptPassword;
import com.veteransconnect.validation.EmailIdentity;
import jakarta.validation.constraints.*;
import java.util.Map;
import com.veteransconnect.security.JwtService;
import com.veteransconnect.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Duration;

/**
 * Handles account registration, login, logout, session lookup, and CSRF token
 * bootstrap for browser clients.
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final UserService userService;
    private final JwtService jwtService;
    private final AuthenticationManager authenticationManager;
    private final AuthRateLimiter authRateLimiter;

    @Value("${security.jwt.cookie-name}")
    private String jwtCookieName;

    @Value("${security.jwt.cookie-secure}")
    private boolean jwtCookieSecure;

    @Value("${security.jwt.cookie-same-site}")
    private String jwtCookieSameSite;

    private final AccountLinks links;

    public record Address(@NotBlank @Email @Size(max = 255) String email) {
        public Address { email = EmailIdentity.canonical(email); }
        @Override public String toString() { return "Address[redacted]"; }
    }

    public record Link(@NotBlank @Size(max = 43) String token) {
        @Override public String toString() { return "Link[redacted]"; }
    }

    public record Reset(@NotBlank @Size(max = 43) String token,
                        @NotBlank @Size(min = 8) @BcryptPassword String password) {
        @Override public String toString() { return "Reset[redacted]"; }
    }

    @PostMapping("/registration-email")
    public ResponseEntity<Void> start(@Valid @RequestBody Address address, HttpServletRequest request) {
        return send(address, request, AccountLinks.Purpose.REGISTER);
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<Void> forgot(@Valid @RequestBody Address address, HttpServletRequest request) {
        return send(address, request, AccountLinks.Purpose.RESET);
    }

    private ResponseEntity<Void> send(Address address, HttpServletRequest request, AccountLinks.Purpose purpose) {
        authRateLimiter.checkAllowed(request, "delivery", address.email());
        links.request(address.email(), purpose);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/verify-email")
    public Map<String, String> preview(@Valid @RequestBody Link link) {
        return Map.of("email", links.preview(link.token()));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<Void> reset(@Valid @RequestBody Reset reset) {
        links.reset(reset.token(), reset.password());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(
            @Valid @RequestBody UserRegistrationRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        authRateLimiter.checkAllowed(httpRequest, "register", request.email());
        links.verifyRegistration(request.token(), request.email());

        var registration = userService.registerUser(request);
        UserResponse user = registration.user();
        // A concurrent revocation must make this issuance stale, never upgrade it to the new version.
        String token = jwtService.generateRegistrationToken(user.email(), registration.sessionVersion());
        addAuthCookie(httpResponse, token);

        AuthResponse authResponse = AuthResponse.of(
                jwtService.remainingMs(token),
                user.id(),
                user.email(),
                user.firstName(),
                user.lastName(),
                user.branchOfService(),
                user.zipCode()
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(authResponse);
    }

    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        authRateLimiter.checkAllowed(httpRequest, "login", request.email());

        var authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(
                        request.email(),
                        request.password()
                )
        );

        UserDetails userDetails = (UserDetails) authentication.getPrincipal();
        String token = jwtService.generateToken(userDetails);
        addAuthCookie(httpResponse, token);

        UserResponse user = userService.getUserByEmail(request.email());

        AuthResponse authResponse = AuthResponse.of(
                jwtService.remainingMs(token),
                user.id(),
                user.email(),
                user.firstName(),
                user.lastName(),
                user.branchOfService(),
                user.zipCode()
        );

        return ResponseEntity.ok(authResponse);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        if (request.getCookies() != null) {
            for (var cookie : request.getCookies()) {
                if (jwtCookieName.equals(cookie.getName())) revoke(cookie.getValue());
            }
        }
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.startsWith("Bearer ")) revoke(authorization.substring(7));
        clearAuthCookie(response);
        return ResponseEntity.noContent().build();
    }

    private void revoke(String token) {
        io.jsonwebtoken.Claims claims;
        try {
            claims = jwtService.sessionClaims(token);
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException invalid) {
            return; // A stale cookie must still be removable. Persistence errors must propagate.
        }
        links.revoke(claims.getSubject(), claims.get("sv", Long.class));
    }

    @GetMapping("/me")
    public ResponseEntity<AuthResponse> me(Principal principal, HttpServletRequest request) {
        UserResponse user = userService.getUserByEmail(principal.getName());

        long remaining = Math.max(0, (long) request.getAttribute("sessionExpiresAt") - System.currentTimeMillis());
        if (remaining == 0) throw new org.springframework.security.authentication.BadCredentialsException("Expired");
        return ResponseEntity.ok(AuthResponse.of(
                remaining,
                user.id(),
                user.email(),
                user.firstName(),
                user.lastName(),
                user.branchOfService(),
                user.zipCode()
        ));
    }

    @GetMapping("/csrf")
    public ResponseEntity<Void> csrf(CsrfToken csrfToken) {
        csrfToken.getToken();
        return ResponseEntity.noContent().build();
    }

    private void addAuthCookie(HttpServletResponse response, String token) {
        ResponseCookie cookie = ResponseCookie.from(jwtCookieName, token)
                .httpOnly(true)
                .secure(jwtCookieSecure)
                .sameSite(jwtCookieSameSite)
                .path("/")
                .maxAge(Duration.ofMillis(jwtService.getExpirationMs()))
                .build();

        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void clearAuthCookie(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(jwtCookieName, "")
                .httpOnly(true)
                .secure(jwtCookieSecure)
                .sameSite(jwtCookieSameSite)
                .path("/")
                .maxAge(Duration.ZERO)
                .build();

        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
