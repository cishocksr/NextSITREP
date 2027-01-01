package com.veteransconnect.client;

import com.veteransconnect.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

@Timeout(10)
class ProviderGateTest {
    private final AtomicLong now = new AtomicLong();
    private final Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
    private final ProviderGate<String, Integer> va =
            new ProviderGate<>(ProviderGate.Provider.VA, 2, 100, 4, 4, 2, 2000,
                    () -> TimeUnit.MILLISECONDS.toNanos(now.get()), clock);
    private final AtomicInteger calls = new AtomicInteger();

    @Test
    void concurrentUsersShareRollingBudgetIncludingFailedAttempts() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = IntStream.range(0, 40).mapToObj(i -> pool.submit(() -> {
                start.await();
                try {
                    va.get("key" + i, "account" + i, calls::incrementAndGet);
                } catch (RateLimitExceededException expected) {
                    return false;
                }
                return true;
            })).toList();
            start.countDown();
            int admitted = 0;
            for (var task : tasks) if (task.get()) admitted++;
            assertThat(admitted).isEqualTo(4);
        }
        now.set(59_999);
        assertThatThrownBy(() -> va.get("new", "other", calls::incrementAndGet))
                .isInstanceOf(RateLimitExceededException.class);
        now.incrementAndGet();
        assertThatThrownBy(() -> va.get("new", "other", () -> { throw new ProviderGate.Unavailable(); }))
                .isInstanceOf(ProviderGate.Unavailable.class);
        assertThat(va.get("new", "other", calls::incrementAndGet)).isEqualTo(5);
        assertThatThrownBy(() -> va.get("another", "other", calls::incrementAndGet))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(va.get("another", "fresh", calls::incrementAndGet)).isEqualTo(6);
    }

    @Test
    void saturatedDistinctRequestsFailFastAndReleaseSlots() throws Exception {
        var gate = new ProviderGate<String, Integer>(ProviderGate.Provider.VA, 2, 100, 2, 10, 3,
                2000, System::nanoTime, clock);
        var started = new CountDownLatch(2);
        var release = new CompletableFuture<Integer>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var leaders = List.of("a", "b").stream().map(key -> pool.submit(() -> gate.get(key, key, () -> {
                started.countDown();
                return release.join();
            }))).toList();
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> gate.get("c", "c", calls::incrementAndGet))
                        .isInstanceOf(RateLimitExceededException.class);
            } finally {
                release.complete(1);
            }
            for (var task : leaders) assertThat(task.get()).isOne();
            assertThat(gate.get("c", "c", calls::incrementAndGet)).isOne();
        }
    }

    @Test
    void lruHitsDoNotExtendTtlOrSpendQuota() {
        for (String key : new String[]{"a", "b", "a", "c", "b"}) va.get(key, key, calls::incrementAndGet);
        assertThat(calls.get()).isEqualTo(4);
        now.set(99);
        assertThat(va.get("b", "d", calls::incrementAndGet)).isEqualTo(4);
        now.set(100);
        assertThatThrownBy(() -> va.get("b", "d", calls::incrementAndGet))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void boundedFollowersCanCancelWithoutCancellingLeader() throws Exception {
        var release = new CompletableFuture<Integer>();
        var started = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var leader = pool.submit(() -> va.get("a", "first", () -> {
                started.countDown();
                return release.join();
            }));
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> va.get("b", "first", calls::incrementAndGet))
                        .isInstanceOf(RateLimitExceededException.class);
                var followers = IntStream.range(0, 16).mapToObj(i ->
                        pool.submit(() -> va.get("a", "other" + i, calls::incrementAndGet))).toList();
                waitFor(16);
                assertThatThrownBy(() -> va.get("a", "extra", calls::incrementAndGet))
                        .isInstanceOf(RateLimitExceededException.class);
                followers.getFirst().cancel(true);
                waitFor(15);
                release.complete(42);
                assertThat(leader.get()).isEqualTo(42);
                for (var task : followers.subList(1, 16)) assertThat(task.get()).isEqualTo(42);
                assertThat(calls.get()).isZero();
            } finally {
                release.complete(42);
            }
        }
    }

    private void waitFor(int expected) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (va.waitingCallers() != expected && System.nanoTime() < end) Thread.yield();
        assertThat(va.waitingCallers()).isEqualTo(expected);
    }

    @Test
    void geocodingPacesFromCompletionEvenOnFailureAndBoundsWaiting() throws Exception {
        var geo = new ProviderGate<String, Integer>(ProviderGate.Provider.NOMINATIM, 1, 5000, 1, 0, 0, 5,
                    () -> TimeUnit.MILLISECONDS.toNanos(now.get()), clock);
        var started = new CountDownLatch(1);
        var release = new CompletableFuture<Integer>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var leader = pool.submit(() -> geo.get("a", "x", () -> {
                started.countDown();
                return release.join();
            }));
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> geo.get("a", "y", calls::incrementAndGet))
                        .isInstanceOf(ProviderGate.Unavailable.class);
                assertThat(geo.waitingCallers()).isZero();
                now.set(2000);
                assertThatThrownBy(() -> geo.get("b", "y", calls::incrementAndGet))
                        .isInstanceOf(RateLimitExceededException.class);
            } finally {
                release.complete(7);
            }
            assertThat(leader.get()).isEqualTo(7);
        }
        now.set(2999);
        assertThat(geo.get("a", "y", calls::incrementAndGet)).isEqualTo(7);
        assertThatThrownBy(() -> geo.get("b", "y", calls::incrementAndGet))
                .isInstanceOf(RateLimitExceededException.class);
        now.set(3000);
        assertThatThrownBy(() -> geo.get("b", "y", () -> { throw new ProviderGate.Unavailable(); }))
                .isInstanceOf(ProviderGate.Unavailable.class);
        now.set(3999);
        assertThatThrownBy(() -> geo.get("b", "y", calls::incrementAndGet))
                .isInstanceOf(RateLimitExceededException.class);
        now.set(4000);
        assertThat(geo.get("b", "y", calls::incrementAndGet)).isOne();
    }

    @Test
    void usesLaterOfHttpDateAndVaResetAndNeverShortensCooldown() {
        var headers = new HttpHeaders();
        headers.set("Retry-After", "Thu, 1 Jan 1970 00:02:00 GMT");
        headers.set("RateLimit-Reset", "90");
        assertThatThrownBy(() -> va.observe(HttpStatus.TOO_MANY_REQUESTS, headers))
                .isInstanceOf(ProviderGate.Unavailable.class);
        headers.set("RateLimit-Remaining", "0");
        headers.set("Retry-After", "5");
        va.observe(HttpStatus.OK, headers);
        now.set(119999);
        assertThatThrownBy(() -> va.get("a", "x", calls::incrementAndGet))
                .isInstanceOf(ProviderGate.Unavailable.class);
        now.incrementAndGet();
        assertThat(va.get("a", "x", calls::incrementAndGet)).isOne();
        va.observe(HttpStatus.OK, headers);
        now.addAndGet(89999);
        assertThatThrownBy(() -> va.get("b", "x", calls::incrementAndGet))
                .isInstanceOf(ProviderGate.Unavailable.class);
        now.incrementAndGet();
        assertThat(va.get("b", "x", calls::incrementAndGet)).isEqualTo(2);
    }

    @Test
    void rejectsInvalidLimitsTimeoutsAndMissingIdentification() {
        for (int budget : new int[]{-1, 0, 1, 61}) {
            assertThatIllegalArgumentException().isThrownBy(() -> ProviderGate.va(budget, 1, 4));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> ProviderGate.va(45, 0, 4));
        assertThatIllegalArgumentException().isThrownBy(() -> ProviderGate.va(45, 9, 0));
        assertThatIllegalArgumentException().isThrownBy(() -> ProviderGate.va(45, 9, 17));
        assertThatIllegalArgumentException().isThrownBy(() -> ProviderTransport.create(0, 1000));
        assertThatIllegalArgumentException().isThrownBy(() -> ProviderTransport.create(100, 30001));
        assertThatIllegalArgumentException().isThrownBy(() -> new GeocodingService(null, " ", true));
    }
}
