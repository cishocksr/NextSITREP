package com.veteransconnect.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.MacAlgorithm;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Generates and validates signed JWT session tokens.
 */
@Service
public class JwtService {

    // Publicly known legacy fallback; never accept it as an explicitly supplied key.
    private static final byte[] LEGACY_DEFAULT_KEY = Base64.getDecoder().decode(
            "VmV0ZXJhbnNDb25uZWN0U2VjcmV0S2V5Rm9yVmV0ZXJhbnNDb25uZWN0MjAyNg=="
    );

    static final int MAX_TOKEN_LENGTH = 4096;
    private final SecretKey signingKey;
    private final MacAlgorithm algorithm;
    private final String headerPrefix;
    private final JwtParser parser;
    private final long jwtExpiration;

    public JwtService(
            @Value("${jwt.secret:}") String secretKey,
            @Value("${jwt.expiration}") long jwtExpiration) {
        this.signingKey = validateSigningKey(secretKey);
        this.jwtExpiration = jwtExpiration;
        // Match the algorithm previously selected by signWith(signingKey) for this key.
        this.algorithm = switch (signingKey.getAlgorithm()) {
            case "HmacSHA256" -> Jwts.SIG.HS256;
            case "HmacSHA384" -> Jwts.SIG.HS384;
            case "HmacSHA512" -> Jwts.SIG.HS512;
            default -> throw new IllegalStateException("Unsupported session signing key");
        };
        String header = "{\"alg\":\"" + algorithm.getId() + "\"}";
        this.headerPrefix = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(header.getBytes(StandardCharsets.US_ASCII)) + ".";

        var builder = Jwts.parser().verifyWith(signingKey);
        var signatures = builder.sig();
        Jwts.SIG.get().values().stream()
                .filter(candidate -> !candidate.getId().equals(algorithm.getId()))
                .forEach(signatures::remove);
        this.parser = builder.build();
    }

    public String generateToken(UserDetails userDetails) {
        return generateToken(new HashMap<>(), userDetails);
    }

    public String generateToken(Map<String, Object> extraClaims, UserDetails userDetails) {
        return Jwts.builder()
                .claims(extraClaims)
                .subject(userDetails.getUsername())
                .issuedAt(new Date(System.currentTimeMillis()))
                .expiration(new Date(System.currentTimeMillis() + jwtExpiration))
                .signWith(signingKey, algorithm)
                .compact();
    }

    public String extractUsername(String token) {
        return extractClaim(token, Claims::getSubject);
    }

    public long getExpirationMs() {
        return jwtExpiration;
    }

    public boolean isTokenValid(String token, UserDetails userDetails) {
        final String username = extractUsername(token);
        return username.equals(userDetails.getUsername()) && !isTokenExpired(token);
    }

    private <T> T extractClaim(String token, Function<Claims, T> claimsResolver) {
        final Claims claims = extractAllClaims(token);
        return claimsResolver.apply(claims);
    }

    private Claims extractAllClaims(String token) {
        requireSessionFormat(token);
        Claims claims = parser.parseSignedClaims(token).getPayload();
        if (claims.getSubject() == null || claims.getSubject().isBlank() || claims.getExpiration() == null) {
            throw new MalformedJwtException("Missing session claims");
        }
        return claims;
    }

    // parseSignedClaims dispatches after generic JWT processing. Only admit our exact
    // alg-only header before parsing, so no zip, enc or alternate header can reach it.
    private void requireSessionFormat(String token) {
        if (token == null || token.length() > MAX_TOKEN_LENGTH || !token.startsWith(headerPrefix)) {
            throw new UnsupportedJwtException("Unsupported session token format");
        }
        int separator = token.indexOf('.', headerPrefix.length());
        if (separator <= headerPrefix.length() || separator == token.length() - 1
                || token.indexOf('.', separator + 1) >= 0) {
            throw new MalformedJwtException("Invalid session token structure");
        }
        requireBase64Url(token.substring(headerPrefix.length(), separator));
        int signatureBytes = requireBase64Url(token.substring(separator + 1));
        if (signatureBytes * Byte.SIZE != algorithm.getKeyBitLength()) {
            throw new MalformedJwtException("Invalid session signature length");
        }
    }

    private static int requireBase64Url(String segment) {
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(segment);
        } catch (IllegalArgumentException invalid) {
            throw new MalformedJwtException("Invalid session token encoding");
        }
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(segment)) {
            throw new MalformedJwtException("Noncanonical session token encoding");
        }
        return bytes.length;
    }

    private boolean isTokenExpired(String token) {
        return extractExpiration(token).before(new Date());
    }

    private Date extractExpiration(String token) {
        return extractClaim(token, Claims::getExpiration);
    }

    /** Reused by startup preflight before database or web-server initialization. */
    public static SecretKey validateSigningKey(String secretKey) {
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalArgumentException("JWT_SECRET is required; no default signing key is allowed");
        }

        final byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(secretKey);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("JWT_SECRET must be valid Base64", ex);
        }

        if (MessageDigest.isEqual(keyBytes, LEGACY_DEFAULT_KEY)) {
            throw new IllegalArgumentException("JWT_SECRET must not use the publicly known legacy signing key");
        }
        if (keyBytes.length < 32) {
            throw new IllegalArgumentException("JWT_SECRET must decode to at least 32 bytes (256 bits)");
        }

        return Keys.hmacShaKeyFor(keyBytes);
    }
}
