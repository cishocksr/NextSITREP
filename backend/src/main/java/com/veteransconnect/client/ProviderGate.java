package com.veteransconnect.client;

import com.veteransconnect.exception.RateLimitExceededException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One monitor per provider. Never hold it during network I/O or a follower wait. */
@Slf4j
public final class ProviderGate<K, V> {
    private record Entry<T>(T value, long created) {}
    private record Attempt(String account, long started) {
        @Override public String toString() { return "Attempt[redacted]"; }
    }

    enum Provider { VA, NOMINATIM }

    private final Provider provider;
    private final int capacity, concurrency, budget, accountBudget;
    private final long ttlNanos, waitMs;
    private final LongSupplier ticker;
    private final Clock clock;
    private final LinkedHashMap<K, Entry<V>> cache = new LinkedHashMap<>(16, .75f, true);
    private final Map<K, CompletableFuture<V>> flights = new HashMap<>();
    private final ArrayDeque<Attempt> attempts = new ArrayDeque<>();
    private final Set<String> active = new HashSet<>();
    private int followers;
    private final Map<String, Integer> waitingByAccount = new HashMap<>();
    private long cooldownUntil = Long.MIN_VALUE;
    private long nextLookup = Long.MIN_VALUE;

    static <K, V> ProviderGate<K, V> va(int budget, int accountBudget, int concurrency) {
        return new ProviderGate<>(Provider.VA, 256, 300_000, concurrency, budget, accountBudget,
                2000, System::nanoTime, Clock.systemUTC());
    }

    static <K, V> ProviderGate<K, V> geo(boolean cacheEnabled) {
        return new ProviderGate<>(Provider.NOMINATIM, cacheEnabled ? 2048 : 0, 86_400_000, 1, 0, 0,
                2000, System::nanoTime, Clock.systemUTC());
    }

    ProviderGate(Provider provider, int capacity, long ttlMs, int concurrency, int budget,
                 int accountBudget, long waitMs, LongSupplier ticker, Clock clock) {
        boolean valid = switch (provider) {
            case VA -> budget >= 2 && budget <= 60 && accountBudget >= 1 && accountBudget < budget
                    && concurrency >= 1 && concurrency <= 16;
            case NOMINATIM -> concurrency == 1 && budget == 0 && accountBudget == 0;
        };
        if (!valid || capacity < 0 || ttlMs <= 0 || waitMs <= 0) {
            throw new IllegalArgumentException("Invalid provider request limits");
        }
        this.provider = provider;
        this.capacity = capacity;
        this.ttlNanos = TimeUnit.MILLISECONDS.toNanos(ttlMs);
        this.concurrency = concurrency;
        this.budget = budget;
        this.accountBudget = accountBudget;
        this.waitMs = waitMs;
        this.ticker = ticker;
        this.clock = clock;
    }

    V get(K key, String account, Supplier<V> load) {
        CompletableFuture<V> flight;
        boolean leader;
        synchronized (this) {
            long now = ticker.getAsLong();
            Entry<V> hit = cache.get(key);
            if (hit != null && now - hit.created < ttlNanos) {
                log.debug("{} cache hit", provider);
                return hit.value;
            }
            cache.remove(key);
            if (Thread.currentThread().isInterrupted()) throw new Unavailable();
            flight = flights.get(key);
            leader = flight == null;
            if (leader) {
                if (now < cooldownUntil) throw new Unavailable();
                admit(account, now);
                flight = new CompletableFuture<>();
                flights.put(key, flight);
                active.add(account);
            } else {
                if (followers >= 16 || (provider == Provider.VA && waitingByAccount.getOrDefault(account, 0) >= 4)) {
                    throw limited();
                }
                waitingByAccount.merge(account, 1, Integer::sum);
                followers++;
            }
        }
        if (!leader) return await(flight, account);

        try {
            log.debug("{} outbound attempt", provider);
            V value = Objects.requireNonNull(load.get());
            synchronized (this) {
                if (capacity > 0) {
                    cache.put(key, new Entry<>(value, ticker.getAsLong()));
                    if (cache.size() > capacity) cache.pollFirstEntry();
                }
            }
            flight.complete(value);
            return value;
        } catch (RuntimeException | Error failure) {
            log.debug("{} lookup failed", provider);
            flight.completeExceptionally(failure);
            throw failure;
        } finally {
            synchronized (this) {
                if (provider == Provider.NOMINATIM) nextLookup = ticker.getAsLong() + TimeUnit.SECONDS.toNanos(1);
                flights.remove(key);
                active.remove(account);
            }
        }
    }

    private void admit(String account, long now) {
        if (flights.size() >= concurrency || active.contains(account) || now < nextLookup) throw limited();
        if (provider == Provider.NOMINATIM) return;
        while (!attempts.isEmpty() && now - attempts.getFirst().started >= TimeUnit.MINUTES.toNanos(1)) attempts.removeFirst();
        if (attempts.size() >= budget ||
                attempts.stream().filter(a -> a.account.equals(account)).count() >= accountBudget) {
            throw limited();
        }
        attempts.addLast(new Attempt(account, now));
    }

    private RateLimitExceededException limited() {
        log.debug("{} admission limited", provider);
        return new RateLimitExceededException("Search is busy. Please wait a minute and try again.");
    }

    synchronized int waitingCallers() {
        return followers;
    }

    private V await(CompletableFuture<V> flight, String account) {
        try {
            return flight.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (TimeoutException e) {
            throw new Unavailable();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            throw new Unavailable();
        } finally {
            synchronized (this) {
                followers--;
                waitingByAccount.compute(account, (key, count) -> count == 1 ? null : count - 1);
            }
        }
    }

    // Inspect headers before decoding a body, including the last successful VA response.
    RestClient.ResponseSpec protect(RestClient.ResponseSpec response) {
        return response.onStatus(status -> status.is2xxSuccessful() || status.value() == 429
                        || status.is3xxRedirection(),
                (request, result) -> observe(result.getStatusCode(), result.getHeaders()));
    }

    synchronized void observe(HttpStatusCode status, HttpHeaders headers) {
        boolean exhausted = provider == Provider.VA && ("0".equals(headers.getFirst("RateLimit-Remaining"))
                || "0".equals(headers.getFirst("X-RateLimit-Remaining-Minute")));
        if (status.value() == 429 || exhausted || (status.value() == 503 && headers.containsHeader("Retry-After"))) {
            long delay = retryMillis(headers.getFirst("Retry-After"));
            if (provider == Provider.VA) delay = Math.max(delay, seconds(headers.getFirst("RateLimit-Reset")));
            long now = ticker.getAsLong();
            long duration = TimeUnit.MILLISECONDS.toNanos(delay > 0 ? delay : 60_000);
            long until = now > Long.MAX_VALUE - duration ? Long.MAX_VALUE : now + duration;
            cooldownUntil = Math.max(cooldownUntil, until);
            log.warn("{} provider cooldown started", provider);
        }
        if (status.value() == 429 || status.is3xxRedirection()) throw new Unavailable();
    }

    private long retryMillis(String value) {
        if (value == null) return 0;
        long numeric = seconds(value);
        if (numeric > 0) return numeric;
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli() - clock.millis();
        } catch (DateTimeException | ArithmeticException ignored) {
            return 0;
        }
    }

    private static long seconds(String value) {
        if (value == null || !value.matches("[0-9]+")) return 0;
        try {
            return TimeUnit.SECONDS.toMillis(Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    public static final class Unavailable extends RuntimeException {
        Unavailable() {
            super("Resource provider temporarily unavailable. Please try again later.");
        }
    }
}
