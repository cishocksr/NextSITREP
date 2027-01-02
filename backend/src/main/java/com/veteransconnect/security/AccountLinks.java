package com.veteransconnect.security;

import com.veteransconnect.repository.UserRepository;
import com.veteransconnect.validation.EmailIdentity;
import io.micrometer.core.instrument.Metrics;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;

@Service
public final class AccountLinks {
    public enum Purpose { REGISTER, RESET }
    public static final class Invalid extends RuntimeException {}
    public static final class Unavailable extends RuntimeException {}
    private record Proof(String email, Purpose purpose, UUID id, long version, long expires) {
        @Override public String toString() { return "Proof[redacted]"; }
    }

    private final Map<String, Proof> pending = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final UserRepository users;
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final Optional<AccountMail> mail;
    private final Clock clock;
    private final long ttl;
    private final boolean postgres;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofPlatform().daemon().name("account-mail").factory());

    @Autowired
    public AccountLinks(UserRepository users, JdbcTemplate jdbc, PasswordEncoder encoder, Optional<AccountMail> mail,
                        @Value("${security.account-link.seconds:900}") long seconds,
                        @Value("${spring.datasource.url}") String url) {
        this(users, jdbc, encoder, mail, seconds, url.startsWith("jdbc:postgresql:"), Clock.systemUTC());
    }

    AccountLinks(UserRepository users, JdbcTemplate jdbc, PasswordEncoder encoder, Optional<AccountMail> mail,
                 long seconds, boolean postgres, Clock clock) {
        if (seconds < 60 || seconds > 3600) throw new IllegalArgumentException("Invalid account link lifetime");
        this.users = users;
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.mail = mail;
        this.clock = clock;
        this.ttl = seconds * 1000;
        this.postgres = postgres;
    }

    // Public response never waits for lookup, hashing, token generation or delivery.
    public void request(String address, Purpose purpose) {
        if (mail.isEmpty()) throw new Unavailable();
        String email = EmailIdentity.canonical(address);
        try {
            worker.execute(() -> deliver(email, purpose));
        } catch (RejectedExecutionException busy) {
            throw new Unavailable();
        }
    }

    private void deliver(String email, Purpose purpose) {
        String key = null;
        try {
            var user = users.findByEmail(email).orElse(null);
            if (purpose == Purpose.REGISTER ? user != null :
                    user == null || !user.isEmailVerified() || user.isDisabled()) return;
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            key = digest(secret);
            synchronized (pending) {
                long now = clock.millis();
                pending.values().removeIf(proof -> proof.expires <= now);
                if (pending.size() >= 1024) throw new Unavailable();
                pending.put(key, new Proof(email, purpose, user == null ? null : user.getId(),
                        user == null ? 0 : user.getSessionVersion(), now + ttl));
            }
            mail.orElseThrow().deliver(email, purpose, secret);
        } catch (RuntimeException failure) {
            synchronized (pending) { pending.remove(key); }
            Metrics.counter("nextsitrep.account.delivery.failed").increment();
        }
    }

    private static String digest(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw new Invalid();
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Proof proof(String token, Purpose purpose, String email, boolean consume) {
        String key = digest(token);
        synchronized (pending) {
            Proof proof = pending.get(key);
            if (proof == null || proof.purpose != purpose || proof.expires <= clock.millis()
                    || (email != null && !proof.email.equals(email))) throw new Invalid();
            if (consume) pending.remove(key);
            return proof;
        }
    }

    public String preview(String token) {
        return proof(token, Purpose.REGISTER, null, false).email;
    }

    public void verifyRegistration(String token, String email) {
        proof(token, Purpose.REGISTER, email, true);
    }

    public void reset(String token, String password) {
        Proof proof = proof(token, Purpose.RESET, null, true);
        String hash = encoder.encode(password);
        // A single conditional write also invalidates every sibling proof and JWT for this version.
        boolean updated = postgres
                ? Boolean.TRUE.equals(jdbc.queryForObject("select public.reset_verified_password(?, ?, ?)",
                        Boolean.class, proof.id, proof.version, hash))
                : jdbc.update("""
                        update users set password_hash=?, session_version=session_version+1, updated_at=current_timestamp
                        where id=? and session_version=? and email_verified and not disabled
                        """, hash, proof.id, proof.version) == 1;
        if (!updated) throw new Invalid();
    }

    public void revoke(String email, long version) {
        if (postgres) {
            jdbc.queryForObject("select public.revoke_sessions(?, ?)", Boolean.class, email, version);
            return;
        }
        jdbc.update("update users set session_version=session_version+1 where email=? and session_version=?",
                email, version);
    }

    @PreDestroy
    public void close() { worker.shutdownNow(); }
}
