package com.veteransconnect.client;

import com.sun.net.httpserver.HttpServer;
import com.veteransconnect.exception.GlobalExceptionHandler;
import com.veteransconnect.exception.RateLimitExceededException;
import com.veteransconnect.model.enums.ResourceCategory;
import com.veteransconnect.repository.SavedResourceRepository;
import com.veteransconnect.repository.UserRepository;
import com.veteransconnect.service.ResourceSearchServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.veteransconnect.support.SavedResourceFixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class ProviderClientTest {
    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://provider.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final VaFacilitiesClient va = new VaFacilitiesClient(builder.build(), "synthetic");
    private final AtomicLong now = new AtomicLong();
    private final ProviderGate<String, GeocodingService.Coordinates> geoGate =
            new ProviderGate<>(ProviderGate.Provider.NOMINATIM, 2, 5000, 1, 0, 0, 2000,
                    () -> TimeUnit.MILLISECONDS.toNanos(now.get()), Clock.systemUTC());
    private final GeocodingService geo = new GeocodingService(builder.build(), "Synthetic/1", geoGate);

    @Test
    @Timeout(10)
    void concurrentNormalizedZipMissesShareOneRequestEvenWithoutACompletedValue() throws Exception {
        var started = new CountDownLatch(1);
        var release = new java.util.concurrent.CompletableFuture<Void>();
        server.expect(anything()).andRespond(request -> {
            started.countDown();
            release.join();
            return withSuccess("[{\"lat\":\"1\",\"lon\":\"2\"}]", MediaType.APPLICATION_JSON).createResponse(request);
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var leader = pool.submit(() -> geo.getCoordinatesForZipCode("12345"));
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                var follower = pool.submit(() -> geo.getCoordinatesForZipCode(" 12345 "));
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                while (geoGate.waitingCallers() == 0 && System.nanoTime() < end) Thread.yield();
                assertThat(geoGate.waitingCallers()).isOne();
                release.complete(null);
                assertThat(follower.get()).isEqualTo(leader.get());
            } finally {
                release.complete(null);
            }
        }
        server.verify();
    }

    @Test
    void sharedProviderResultsGetFreshAccountSpecificSavedFlags() {
        var users = mock(UserRepository.class);
        var saved = mock(SavedResourceRepository.class);
        var first = user("first@example.test");
        var second = user("second@example.test");
        when(users.findByEmail(first.getEmail())).thenReturn(Optional.of(first));
        when(users.findByEmail(second.getEmail())).thenReturn(Optional.of(second));
        when(saved.findByUser(first)).thenReturn(List.of(resource(first, "fixture", VaFacilitiesClient.SOURCE_API)));
        when(saved.findByUser(second)).thenReturn(List.of());
        var service = new ResourceSearchServiceImpl(geo, va, saved, users);
        server.expect(requestTo("https://provider.test/search?postalcode=12345&country=us&format=json&limit=1"))
                .andExpect(header("User-Agent", "Synthetic/1"))
                .andExpect(headerDoesNotExist("apikey"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(headerDoesNotExist("Cookie"))
                .andRespond(withSuccess("[{\"lat\":\"1\",\"lon\":\"2\"}]", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://provider.test/services/va_facilities/v1/facilities"
                        + "?lat=1.0&long=2.0&radius=50&type=health&per_page=20"))
                .andExpect(header("apikey", "synthetic"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(headerDoesNotExist("Cookie"))
                .andRespond(withSuccess("""
                {"data":[{"id":"fixture","attributes":{"name":"Clinic","facilityType":"va_health_facility"}}]}
                """, MediaType.APPLICATION_JSON));
        var a = service.search("12345", ResourceCategory.HEALTHCARE, "clinic", 50, first.getEmail());
        var b = service.search(" 12345 ", ResourceCategory.HEALTHCARE, null, null, second.getEmail());
        assertThat(a.getFirst().isSaved()).isTrue();
        assertThat(b.getFirst().isSaved()).isFalse();
        assertThat(a.toString() + b).doesNotContain("Original notes", first.getEmail(), second.getEmail());
        server.verify();
    }

    @Test
    void keysIncludeEveryVariableAndOnlyValidResponsesAreCached() {
        server.expect(anything()).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        for (int i = 0; i < 5; i++) {
            server.expect(anything()).andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));
        }
        assertThatThrownBy(() -> va.searchFacilities(0, 2, "health", 50))
                .isInstanceOf(VaFacilitiesClient.VaFacilitiesServiceUnavailableException.class);
        assertThat(va.searchFacilities(0, 2, "health", 50)).isEmpty();
        va.searchFacilities(-0.0, 2, "health", 50);
        va.searchFacilities(1, 2, "health", 50);
        va.searchFacilities(0, 3, "health", 50);
        va.searchFacilities(0, 2, "benefits", 50);
        va.searchFacilities(0, 2, "health", 51);
        server.verify();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"bogus", "-5", "1234567890123456789012345", "3"})
    void geocoderSharesCooldownAndRecovers(String guidance) {
        var response = withStatus(HttpStatus.TOO_MANY_REQUESTS).body("private-marker");
        if (guidance != null) response.header("Retry-After", guidance);
        server.expect(anything()).andRespond(response);
        server.expect(anything()).andRespond(withSuccess("[{\"lat\":\"1\",\"lon\":\"2\"}]", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> geo.getCoordinatesForZipCode("12345"))
                .isInstanceOf(ProviderGate.Unavailable.class).hasMessageNotContaining("private-marker");
        now.set("3".equals(guidance) ? 2999 : 59999);
        assertThatThrownBy(() -> geo.getCoordinatesForZipCode("54321")).isInstanceOf(ProviderGate.Unavailable.class);
        now.incrementAndGet();
        assertThat(geo.getCoordinatesForZipCode("54321").latitude()).isEqualTo(1);
        server.verify();
    }

    @Test
    void upstreamAndLocalLimitsAreDistinctAndProviderSpecific() {
        server.expect(anything()).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header("RateLimit-Reset", "30"));
        server.expect(anything()).andRespond(withSuccess("[{\"lat\":\"1\",\"lon\":\"2\"}]", MediaType.APPLICATION_JSON));
        var handler = new GlobalExceptionHandler();
        assertThatThrownBy(() -> va.searchFacilities(1, 2, "health", 50))
                .isInstanceOfSatisfying(ProviderGate.Unavailable.class, e ->
                        assertThat(handler.handleVaFacilitiesException(e).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> va.searchFacilities(1, 2, "benefits", 50, "other"))
                .isInstanceOf(ProviderGate.Unavailable.class);
        geo.getCoordinatesForZipCode("12345");
        assertThatThrownBy(() -> geo.getCoordinatesForZipCode("54321"))
                .isInstanceOfSatisfying(RateLimitExceededException.class, e ->
                        assertThat(handler.handleRateLimitExceededException(e).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        server.verify();
    }

    @Test
    @Timeout(10)
    void loopbackDropRedirectAndTimeoutEachCostExactlyOneAttempt() throws Exception {
        var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var release = new CountDownLatch(1);
        stub.createContext("/", exchange -> {
            try (exchange) {
                switch (calls.incrementAndGet()) {
                    case 1 -> { return; }
                    case 2 -> {
                        exchange.getResponseHeaders().set("Location", "/redirect");
                        exchange.sendResponseHeaders(302, -1);
                    }
                    default -> release.await();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        stub.start();
        try {
            var client = new VaFacilitiesClient(RestClient.builder(), "http://127.0.0.1:" + stub.getAddress().getPort(),
                    "synthetic", 1000, 1000, 3, 2, 2);
            for (int i = 1; i <= 3; i++) {
                String account = "synthetic" + i;
                assertThatThrownBy(() -> client.searchFacilities(1, 2, "health", 50, account))
                        .isInstanceOfAny(VaFacilitiesClient.VaFacilitiesServiceUnavailableException.class,
                                ProviderGate.Unavailable.class);
                assertThat(calls.get()).isEqualTo(i);
            }
            assertThatThrownBy(() -> client.searchFacilities(1, 2, "health", 50, "another"))
                    .isInstanceOf(RateLimitExceededException.class);
            assertThat(calls.get()).isEqualTo(3);
        } finally {
            release.countDown();
            stub.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{\"id\":\"a\"}", "{\"id\":\"a\",\"attributes\":{\"name\":\"Clinic\"}}",
            "{\"id\":\"a\",\"attributes\":{\"name\":\" \",\"facilityType\":\"va_health_facility\"}}",
            "{\"id\":\"a\",\"attributes\":{\"name\":\"Clinic\",\"facilityType\":\"unknown\"}}",
            "{\"id\":\"a\",\"attributes\":{\"name\":\"Clinic\",\"facilityType\":\"vet_center\"}}"})
    void invalidRowsCannotMasqueradeAsEmptyOrEnterCache(String row) {
        server.expect(anything()).andRespond(withSuccess("{\"data\":[" + row + "]}", MediaType.APPLICATION_JSON));
        server.expect(anything()).andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> va.searchFacilities(1, 2, "health", 50)).isInstanceOf(ProviderGate.Unavailable.class);
        assertThat(va.searchFacilities(1, 2, "health", 50)).isEmpty();
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "Infinity", "-91", "91"})
    void rejectsInvalidGeocodesAndDoesNotExposeProviderValues(String lat) {
        server.expect(anything()).andRespond(withSuccess("[{\"lat\":\"" + lat + "\",\"lon\":\"2\"}]", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> geo.getCoordinatesForZipCode("12345"))
                .isInstanceOf(GeocodingService.GeocodingServiceUnavailableException.class)
                .hasMessageNotContaining("12345").hasMessageNotContaining(lat);
        server.verify();
    }

    @Test
    void handlesNullDistanceEntriesAndRejectsInvalidDistances() {
        String body = """
                {"data":[{"id":"a","attributes":{"name":"Office","facilityType":"va_benefits_facility"}}],
                "meta":{"distances":[null,{"id":"a","distance":%s}]}}
                """;
        for (String distance : List.of("-1", "\"NaN\"", "3")) {
            server.expect(anything()).andRespond(withSuccess(body.formatted(distance), MediaType.APPLICATION_JSON));
        }
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> va.searchFacilities(1, 2, "benefits", 50)).isInstanceOf(ProviderGate.Unavailable.class);
        }
        assertThat(va.searchFacilities(1, 2, "benefits", 50).getFirst().distanceMiles()).isEqualTo(3);
        server.verify();
    }

    @Test
    void credentialFailureDoesNotExposeOperatorDetails() {
        var response = new GlobalExceptionHandler().handleVaFacilitiesException(
                new VaFacilitiesClient.VaFacilitiesConfigurationException("marker"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().toString()).doesNotContain("marker", "VA_API_KEY");
    }

    @Test
    void upstreamErrorsCannotTurnIntoAnEmptySuccess() {
        server.expect(anything()).andRespond(withSuccess("""
                {"data":[],"errors":[{"detail":"private-marker"}]}
                """, MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> va.searchFacilities(1, 2, "health", 50))
                .isInstanceOf(VaFacilitiesClient.VaFacilitiesServiceUnavailableException.class)
                .hasMessageNotContaining("private-marker").hasNoCause();
        assertThat(new GeocodingService.Coordinates(12.34, 56.78).toString()).isEqualTo("Coordinates[redacted]");
        server.verify();
    }
}
