package com.veteransconnect.security;

import com.veteransconnect.exception.RateLimitExceededException;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

@Timeout(10)
class AdmissionWindowTest {
    private final AtomicLong now = new AtomicLong();
    private final AdmissionWindow window = new AdmissionWindow("test",
            new AdmissionWindow.Limits(4, 2, 2, 2, 1), 1501, now::get);

    @Test
    void distributedRequestsCannotRaceTheRollingBoundary() throws Exception {
        assertThat(race("initial")).isEqualTo(4);
        now.set(1500);
        assertThat(race("before")).isZero();
        now.incrementAndGet();
        assertThat(race("boundary")).isEqualTo(4);
        assertThat(window.retainedAttempts()).isEqualTo(4);
        assertThat(window.retainedIdentities()).isEqualTo(8);
    }

    private int race(String prefix) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var attempts = IntStream.range(0, 64).mapToObj(i -> pool.submit(() -> {
                start.await();
                try {
                    window.record(prefix + i, "account" + i);
                    return 1;
                } catch (RateLimitExceededException ignored) {
                    return 0;
                }
            })).toList();
            start.countDown();
            int accepted = 0;
            for (var result : attempts) accepted += result.get();
            return accepted;
        }
    }

    @Test
    void saturationCannotDisplaceLiveAccountsOrExtendTheirWindow() {
        window.record("old", "old");
        now.set(1000);
        window.record("a", "target");
        window.record("b", "target");
        window.record("c", "other");
        for (int i = 0; i < 500; i++) {
            String key = "fresh" + i;
            assertThatThrownBy(() -> window.record(key, key))
                    .isInstanceOfSatisfying(RateLimitExceededException.class,
                            e -> assertThat(e.retryAfterSeconds()).isEqualTo(2));
        }
        assertThat(window.retainedAttempts()).isEqualTo(4);
        assertThat(window.retainedIdentities()).isEqualTo(7);
        now.set(1501);
        assertThatThrownBy(() -> window.record("new", "target")).isInstanceOf(RateLimitExceededException.class);
        window.record("new", "independent");
        now.set(2501);
        window.record("new", "target");
        assertThat(window.retainedIdentities()).isEqualTo(3);
    }

    @Test
    void activeWorkSurvivesWindowExpiryAndReleasesOnCompletion() {
        window.enter("a", "first");
        now.set(2000);
        assertThatThrownBy(() -> window.enter("b", "first")).isInstanceOf(RateLimitExceededException.class);
        assertThatThrownBy(() -> window.enter("a", "second")).isInstanceOf(RateLimitExceededException.class);
        window.enter("b", "second");
        assertThatThrownBy(() -> window.enter("c", "third"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        e -> assertThat(e.retryAfterSeconds()).isOne());
        window.leave("a", "first");
        window.enter("c", "first");
        window.leave("b", "second");
        window.leave("c", "first");
    }

    @Test
    void filterReleasesSlotsAfterUnexpectedFailure() throws Exception {
        var env = new MockEnvironment().withProperty("security.admission.api.concurrent", "1")
                .withProperty("security.admission.api.per-identity", "1");
        var filter = new AdmissionFilter(env, AdmissionFilter.Stage.INGRESS);
        var request = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> { throw new IOException("synthetic"); })).isInstanceOf(IOException.class);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> response.setStatus(204));
        assertThat(response.getStatus()).isEqualTo(204);
    }

    @Test
    void independentAuthCapsCoverRotationAndRecoverAtExactExpiry() {
        var limiter = new AuthRateLimiter(2, 1501, 3, 2, 10, now::get);
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.1");
        limiter.checkAllowed(request, "login", " Example@example.test ");
        request.setRemoteAddr("192.0.2.2");
        limiter.checkAllowed(request, "login", "example@EXAMPLE.test");
        request.setRemoteAddr("192.0.2.3");
        assertThatThrownBy(() -> limiter.checkAllowed(request, "login", "example@example.test"))
                .isInstanceOf(RateLimitExceededException.class);
        for (int i = 0; i < 3; i++) limiter.checkAllowed(request, "login", i + "@example.test");
        assertThatThrownBy(() -> limiter.checkAllowed(request, "login", "other@example.test"))
                .isInstanceOf(RateLimitExceededException.class);
        limiter.checkAllowed(request, "register", "a@example.test");
        limiter.checkAllowed(request, "register", "b@example.test");
        assertThatThrownBy(() -> limiter.checkAllowed(request, "register", "c@example.test"))
                .isInstanceOf(RateLimitExceededException.class);
        now.set(1501);
        limiter.checkAllowed(request, "login", "example@example.test");
    }

    @Test
    void countersHaveOnlyFixedOperationAndOutcomeTags() {
        var registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        try {
            window.record("client-marker", "email-marker");
            window.record("client-marker", "email-marker");
            assertThatThrownBy(() -> window.record("client-marker", "email-marker"))
                    .hasMessageNotContaining("marker").hasNoCause();
            var counters = registry.get("nextsitrep.admission").tag("operation", "test").counters();
            assertThat(counters).hasSize(2).allSatisfy(counter -> {
                assertThat(counter.getId().getTags()).hasSize(2);
                assertThat(counter.getId().getTag("result")).isIn("admitted", "rejected");
                assertThat(counter.count()).isEqualTo("admitted".equals(counter.getId().getTag("result")) ? 2 : 1);
            });
        } finally {
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void invalidOrUnboundedConfigurationFailsClosed() {
        assertThatIllegalArgumentException().isThrownBy(() -> new AuthRateLimiter(0, 1000, 5, 5, 6));
        assertThatIllegalArgumentException().isThrownBy(() -> new AuthRateLimiter(2, 0, 5, 5, 6));
        assertThatIllegalArgumentException().isThrownBy(() -> new AuthRateLimiter(2, 1000, 5, 5, 50001));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdmissionFilter(
                new MockEnvironment().withProperty("security.admission.write.concurrent", "0"),
                AdmissionFilter.Stage.OPERATION));
    }
}
