package com.veteransconnect.security;

import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.SecretKey;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class JwtContainmentTest {
    private static final String SUBJECT = "session@example.invalid";
    private static final String COOKIE = "vc_session";
    private final UserDetailsService users = mock(UserDetailsService.class);
    private final FilterChain chain = mock(FilterChain.class);
    private final SecretKey key = Jwts.SIG.HS512.key().build();
    private final JwtService service = serviceFor(key);

    private static JwtService serviceFor(SecretKey key) {
        return new JwtService(Base64.getEncoder().encodeToString(key.getEncoded()), 60_000);
    }

    private static JwtBuilder session() {
        return Jwts.builder().issuer("nextsitrep:test").audience().add("nextsitrep:test:api").and()
                .claim("sv", 0L).subject(SUBJECT).issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse authenticate(JwtService jwt, String token, boolean bearer) throws Exception {
        var filter = new JwtAuthenticationFilter(jwt, users);
        ReflectionTestUtils.setField(filter, "jwtCookieName", COOKIE);
        var request = new MockHttpServletRequest("GET", "/api/v1/resources/saved");
        request.setServletPath("/api/v1/resources/saved");
        if (bearer) {
            request.addHeader("Authorization", "Bearer " + token);
        } else {
            request.setCookies(new Cookie(COOKIE, token));
        }
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    private void assertRejected(String token, boolean bearer) throws Exception {
        var response = authenticate(service, token, bearer);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).isEqualTo(
                "{\"message\":\"Invalid or expired token\",\"status\":401}");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(users, chain);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unsupportedFormatsNeverEnterTheLibraryParser(boolean bearer) throws Exception {
        // Checking only a 401 would not distinguish preflight rejection from failure after decompression.
        JwtParser parser = mock(JwtParser.class);
        ReflectionTestUtils.setField(service, "parser", parser);
        var encryptionKey = Jwts.ENC.A256GCM.key().build();
        String valid = session().signWith(key).compact();
        String[] parts = valid.split("\\.");
        String prefix = parts[0] + ".";
        String suffix = "." + parts[2];
        String oversized = session().claim("padding", "a".repeat(3100)).signWith(key).compact();
        assertThat(oversized.length()).isGreaterThan(JwtService.MAX_TOKEN_LENGTH);

        for (String token : List.of(
                session().encryptWith(encryptionKey, Jwts.ENC.A256GCM).compact(),
                session().compressWith(Jwts.ZIP.DEF).encryptWith(encryptionKey, Jwts.ENC.A256GCM).compact(),
                session().compressWith(Jwts.ZIP.DEF).signWith(key).compact(),
                session().compressWith(Jwts.ZIP.GZIP).signWith(key).compact(),
                session().compact(),
                session().signWith(key, Jwts.SIG.HS256).compact(),
                session().header().type("JWT").and().signWith(key).compact(),
                "invalid", valid + ".extra", prefix + suffix, prefix + parts[1] + ".",
                prefix + "!" + suffix, prefix + parts[1] + "=" + suffix,
                prefix + parts[1] + ".AA", oversized)) {
            assertRejected(token, bearer);
        }
        verifyNoInteractions(parser);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void realParserStillRejectsWrongSignaturesExpiredAndIncompleteClaims(boolean bearer) throws Exception {
        assertRejected(session().signWith(Jwts.SIG.HS512.key().build()).compact(), bearer);
        assertRejected(session().expiration(new Date(0)).signWith(key).compact(), bearer);
        assertRejected(Jwts.builder().subject(SUBJECT).signWith(key).compact(), bearer);
        assertRejected(Jwts.builder().expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(key).compact(), bearer);
    }

    @ParameterizedTest
    @ValueSource(ints = {32, 47, 48, 63, 64, 80})
    void scopedTokensAuthenticateWithTheOriginalKeySelection(int bytes) throws Exception {
        byte[] secret = new byte[bytes];
        new SecureRandom().nextBytes(secret);
        SecretKey originalKey = Keys.hmacShaKeyFor(secret);
        JwtService jwt = serviceFor(originalKey);
        String token = session().signWith(originalKey).compact();
        var user = User.withUsername(SUBJECT).password("unused").roles("VETERAN").build();
        when(users.loadUserByUsername(SUBJECT)).thenReturn(user);
        for (boolean bearer : List.of(true, false)) {
            SecurityContextHolder.clearContext();
            assertThat(authenticate(jwt, token, bearer).getStatus()).isEqualTo(200);
            assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isSameAs(user);
        }
        verify(chain, times(2)).doFilter(any(), any());
    }

    @Test
    void validSignatureDoesNotAuthenticateADifferentUser() {
        var other = User.withUsername("other@example.invalid").password("unused").roles("VETERAN").build();
        assertThat(service.isTokenValid(session().signWith(key).compact(), other)).isFalse();
    }
}
