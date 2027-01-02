package com.veteransconnect.security;

import com.veteransconnect.exception.RateLimitExceededException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** One atomic rolling window per operation. Never evict a live identity to make room. */
final class AdmissionWindow {
    record Limits(int total, int client, int account, int concurrent, int perIdentity) {
        Limits {
            if (total < 1 || total > 50_000 || client < 1 || client > total
                    || account < 1 || account > total || concurrent < 1 || concurrent > 256
                    || perIdentity < 1 || perIdentity > concurrent) {
                throw new IllegalArgumentException("Invalid request admission limits");
            }
        }
    }

    private record Attempt(long time, String client, String account) {
        @Override public String toString() { return "Attempt[redacted]"; }
    }

    private final ArrayDeque<Attempt> attempts = new ArrayDeque<>();
    private final Map<String, Integer> clients = new HashMap<>();
    private final Map<String, Integer> accounts = new HashMap<>();
    private final Map<String, Integer> activeClients = new HashMap<>();
    private final Map<String, Integer> activeAccounts = new HashMap<>();
    private final Limits limits;
    private final long windowMs;
    private final LongSupplier ticker;
    private final Counter admitted;
    private final Counter rejected;
    private int active;

    AdmissionWindow(String operation, Limits limits, long windowMs, LongSupplier ticker) {
        if (windowMs < 1 || windowMs > 86_400_000L) throw new IllegalArgumentException("Invalid request window");
        this.limits = limits;
        this.windowMs = windowMs;
        this.ticker = ticker;
        admitted = Metrics.counter("nextsitrep.admission", "operation", operation, "result", "admitted");
        rejected = Metrics.counter("nextsitrep.admission", "operation", operation, "result", "rejected");
    }

    // Longer authentication histories are counted inside the short-lived AUTH filter lease.
    synchronized void record(String client, String account) {
        admit(client, account, false);
    }

    synchronized void enter(String client, String account) {
        admit(client, account, true);
    }

    private void admit(String client, String account, boolean trackConcurrency) {
        long now = ticker.getAsLong();
        while (!attempts.isEmpty() && now - attempts.getFirst().time >= windowMs) {
            Attempt expired = attempts.removeFirst();
            remove(clients, expired.client);
            remove(accounts, expired.account);
        }
        if (attempts.size() >= limits.total || clients.getOrDefault(client, 0) >= limits.client
                || accounts.getOrDefault(account, 0) >= limits.account) {
            reject((windowMs + 999) / 1000);
        }
        if (active >= limits.concurrent || activeClients.getOrDefault(client, 0) >= limits.perIdentity
                || activeAccounts.getOrDefault(account, 0) >= limits.perIdentity) {
            reject(1);
        }
        attempts.addLast(new Attempt(now, client, account));
        add(clients, client);
        add(accounts, account);
        if (trackConcurrency) {
            active++;
            add(activeClients, client);
            add(activeAccounts, account);
        }
        admitted.increment();
    }

    synchronized void leave(String client, String account) {
        active--;
        remove(activeClients, client);
        remove(activeAccounts, account);
    }

    private void reject(long seconds) {
        rejected.increment();
        throw new RateLimitExceededException(seconds);
    }

    private static void add(Map<String, Integer> counts, String key) {
        if (key != null) counts.merge(key, 1, Integer::sum);
    }

    private static void remove(Map<String, Integer> counts, String key) {
        if (key != null) counts.compute(key, (ignored, count) -> count == 1 ? null : count - 1);
    }

    synchronized int retainedAttempts() { return attempts.size(); }
    synchronized int retainedIdentities() { return clients.size() + accounts.size(); }
}
