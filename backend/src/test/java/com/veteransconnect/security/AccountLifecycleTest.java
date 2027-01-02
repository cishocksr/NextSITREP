package com.veteransconnect.security;

import com.veteransconnect.TestMailbox;
import com.veteransconnect.controller.AuthController;
import com.veteransconnect.dto.UserRegistrationRequest;
import com.veteransconnect.service.UserService;
import com.veteransconnect.service.UserServiceImpl;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import com.veteransconnect.repository.UserRepository;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.veteransconnect.security.AccountLinks.Purpose.*;
import static com.veteransconnect.support.SavedResourceFixtures.user;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountLifecycleTest {
    private static final String EMAIL = "owner@example.test";
    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    private final Clock clock = mock(Clock.class);
    private final UserRepository users = mock(UserRepository.class);
    private final TestMailbox mail = new TestMailbox();

    AccountLifecycleTest() {
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));
    }

    private AccountLinks links(AccountMail delivery) {
        return new AccountLinks(users, mock(JdbcTemplate.class), mock(PasswordEncoder.class),
                Optional.ofNullable(delivery), 60, false, clock);
    }

    @Test
    void revocationBetweenRegistrationCommitAndSigningCannotUpgradeTheCookie() {
        var account = user(EMAIL);
        account.setSessionVersion(7);
        var request = new UserRegistrationRequest(EMAIL, "Test", "Owner", account.getBranchOfService(),
                "12345", "synthetic password");
        when(users.saveAndFlush(any())).thenReturn(account);
        var registration = new UserServiceImpl(users, mock(PasswordEncoder.class));
        var boundary = mock(UserService.class);
        when(boundary.registerUser(request)).thenAnswer(call -> {
            var created = registration.registerUser(request);
            // Deterministic interleaving: the write committed, then logout won before the controller resumed.
            account.setSessionVersion(8);
            return created;
        });
        var jwt = new JwtService(Base64.getEncoder().encodeToString(Jwts.SIG.HS256.key().build().getEncoded()),
                60000, "test", clock);
        var controller = new AuthController(boundary, jwt, null, mock(AuthRateLimiter.class), mock(AccountLinks.class));
        ReflectionTestUtils.setField(controller, "jwtCookieName", "vc_session");
        ReflectionTestUtils.setField(controller, "jwtCookieSameSite", "Lax");
        var response = new MockHttpServletResponse();
        controller.register(request, new MockHttpServletRequest(), response);
        String issued = response.getCookie("vc_session").getValue();
        assertThat(jwt.sessionClaims(issued).get("sv", Long.class)).isEqualTo(7L);
        assertThat(jwt.isTokenValid(issued, new SessionPrincipal(account))).isFalse();
        verify(users, never()).findByEmail(any());
    }

    @Test
    void remainingExpiryVersionAndEnvironmentAreEnforcedWithIdenticalKeys() {
        var key = Jwts.SIG.HS256.key().build();
        String secret = Base64.getEncoder().encodeToString(key.getEncoded());
        var issuer = new JwtService(secret, 60000, "aws-dev", clock);
        var other = new JwtService(secret, 60000, "prod", clock);
        var account = user(EMAIL);
        var principal = new SessionPrincipal(account);
        String jwt = issuer.generateToken(principal);
        now.addAndGet(12750);
        assertThat(issuer.remainingMs(jwt)).isEqualTo(47250);
        assertThat(issuer.isTokenValid(jwt, principal)).isTrue();
        assertThatThrownBy(() -> other.extractUsername(jwt)).isInstanceOf(JwtException.class);
        account.setSessionVersion(1);
        assertThat(issuer.isTokenValid(jwt, new SessionPrincipal(account))).isFalse();
        String legacy = Jwts.builder().subject(EMAIL).expiration(new java.util.Date(now.get()+60000))
                .signWith(key).compact();
        assertThatThrownBy(() -> issuer.extractUsername(legacy)).isInstanceOf(JwtException.class);
        now.addAndGet(48000);
        assertThatThrownBy(() -> issuer.extractUsername(jwt)).isInstanceOf(JwtException.class);
    }

    @Test
    void linksAreBoundToRecipientPurposeAndExpiryAndNeverReserveAnAccount() throws Exception {
        var links = links(mail);
        try {
            links.request(" Owner@Example.test ", REGISTER);
            String token = mail.take(EMAIL, REGISTER);
            assertThat(links.preview(token)).isEqualTo(EMAIL);
            assertThat(links.preview(token)).isEqualTo(EMAIL);
            assertThatThrownBy(() -> links.reset(token, "synthetic password")).isInstanceOf(AccountLinks.Invalid.class);
            assertThatThrownBy(() -> links.verifyRegistration(token, "other@example.test")).isInstanceOf(AccountLinks.Invalid.class);
            links.verifyRegistration(token, EMAIL);
            assertThatThrownBy(() -> links.verifyRegistration(token, EMAIL)).isInstanceOf(AccountLinks.Invalid.class);
            links.request(EMAIL, REGISTER);
            String second = mail.take(EMAIL, REGISTER);
            now.addAndGet(60000);
            assertThatThrownBy(() -> links.preview(second)).isInstanceOf(AccountLinks.Invalid.class);
            var account = user(EMAIL);
            account.setEmailVerified(true);
            when(users.findByEmail(EMAIL)).thenReturn(Optional.of(account));
            links.request(EMAIL, RESET);
            String recovery = mail.take(EMAIL, RESET);
            assertThatThrownBy(() -> links.preview(recovery)).isInstanceOf(AccountLinks.Invalid.class);
            now.addAndGet(60000);
            assertThatThrownBy(() -> links.reset(recovery, "synthetic password")).isInstanceOf(AccountLinks.Invalid.class);
            verify(users, never()).saveAndFlush(any());
            assertThat(new com.veteransconnect.controller.AuthController.Reset(recovery,"private-marker").toString())
                    .doesNotContain(recovery,"private-marker");
        } finally { links.close(); }
    }

    @Test
    void legacyAndDisabledAccountsNeverReceiveResetAndRegistrationCannotOverwrite() throws Exception {
        var legacy = user(EMAIL);
        var disabled = user("disabled@example.test");
        disabled.setDisabled(true);
        disabled.setEmailVerified(true);
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(legacy));
        when(users.findByEmail(disabled.getEmail())).thenReturn(Optional.of(disabled));
        var links = links(mail);
        try {
            links.request(EMAIL, RESET);
            links.request(EMAIL, REGISTER);
            links.request(disabled.getEmail(), RESET);
            links.request("unknown@example.test", RESET);
            // FIFO sentinel proves earlier requests completed without delivery.
            links.request("next@example.test", REGISTER);
            mail.take("next@example.test", REGISTER);
            verify(users, never()).saveAndFlush(any());
        } finally { links.close(); }
    }

    @Test
    void deliveryCannotBlockTheRequestOrGrowAnUnboundedQueue() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var links = links((recipient,purpose,token) -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        try {
            links.request(EMAIL, REGISTER);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            for (int i=0;i<32;i++) links.request(EMAIL, REGISTER);
            assertThatThrownBy(() -> links.request(EMAIL, REGISTER)).isInstanceOf(AccountLinks.Unavailable.class);
            assertThatThrownBy(() -> links(null).request(EMAIL, RESET)).isInstanceOf(AccountLinks.Unavailable.class);
        } finally { links.close(); release.countDown(); }
    }
}
