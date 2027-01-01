package com.veteransconnect.client;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.veteransconnect.exception.ResourceAlreadySavedException;
import com.veteransconnect.model.SavedResource;
import com.veteransconnect.model.enums.ResourceCategory;
import com.veteransconnect.repository.SavedResourceRepository;
import com.veteransconnect.repository.UserRepository;
import com.veteransconnect.service.ResourceSearchServiceImpl;
import com.veteransconnect.service.SavedResourceServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.veteransconnect.support.SavedResourceFixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class SensitiveLoggingTest {
    private static final String EMAIL = "marker@example.test";
    private static final String KEY = "synthetic-key-marker";
    private static final String BODY = "body-marker Cookie: synthetic-cookie-marker " + KEY;
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final Map<Logger, Level> levels = new HashMap<>();
    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://provider.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    @BeforeEach
    void captureApplicationLogs() {
        events.start();
        for (Class<?> type : List.of(GeocodingService.class, VaFacilitiesClient.class, ProviderGate.class,
                ResourceSearchServiceImpl.class, SavedResourceServiceImpl.class)) {
            Logger logger = (Logger) LoggerFactory.getLogger(type);
            levels.put(logger, logger.getLevel());
            logger.setLevel(Level.DEBUG);
            logger.addAppender(events);
        }
    }

    @AfterEach
    void restoreLoggers() {
        levels.forEach((logger, level) -> {
            logger.detachAppender(events);
            logger.setLevel(level);
        });
        events.stop();
    }

    private void assertDiagnostics(String... expected) {
        server.verify();
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(expected);
        assertThat(events.list).allSatisfy(event -> {
            assertThat(event.getThrowableProxy()).isNull();
            Object[] args = event.getArgumentArray();
            if (event.getLoggerName().equals(ProviderGate.class.getName())) {
                assertThat(args).singleElement().isIn(ProviderGate.Provider.NOMINATIM, ProviderGate.Provider.VA);
            } else if (args != null) {
                assertThat(args).singleElement().isIn(0, 403, 503);
            }
        });
    }

    @Test
    void searchAndCacheKeepLocationQueryAndAccountOutOfDiagnostics() {
        server.expect(anything()).andRespond(withSuccess(
                "[{\"lat\":\"40.1234\",\"lon\":\"-73.5678\"}]", MediaType.APPLICATION_JSON));
        server.expect(anything()).andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));
        var geo = new GeocodingService(builder.build(), "synthetic-agent", true);
        var search = new ResourceSearchServiceImpl(geo, new VaFacilitiesClient(builder.build(), KEY),
                mock(SavedResourceRepository.class), mock(UserRepository.class));

        assertThat(search.search("12345", ResourceCategory.HEALTHCARE, "keyword-marker", 25, EMAIL)).isEmpty();
        geo.getCoordinatesForZipCode("12345");
        assertDiagnostics("Resource search started", "NOMINATIM outbound attempt",
                "Geocoding lookup succeeded", "VA outbound attempt",
                "VA API returned 0 facilities", "NOMINATIM cache hit");
    }

    @Test
    void savedOperationsAndDuplicateFailureKeepUserResourceAndNotesPrivate() {
        var users = mock(UserRepository.class);
        var repository = mock(SavedResourceRepository.class);
        var service = new SavedResourceServiceImpl(repository, users);
        var owner = user(EMAIL);
        owner.setId(UUID.randomUUID());
        var saved = resource(owner, "external-marker", "fixture");
        saved.setId(UUID.randomUUID());
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(owner));
        when(repository.saveAndFlush(any(SavedResource.class))).thenReturn(saved);
        when(repository.findById(saved.getId())).thenReturn(Optional.of(saved));
        when(repository.existsByUserAndExternalIdAndSourceApi(owner, "external-marker", "fixture"))
                .thenReturn(false, true);

        var input = request("external-marker", "fixture");
        service.saveResource(EMAIL, input);
        assertThatThrownBy(() -> service.saveResource(EMAIL, input)).isInstanceOf(ResourceAlreadySavedException.class);
        service.updateNotes(EMAIL, saved.getId(), "private-note-marker");
        service.unsaveResource(EMAIL, saved.getId());
        assertDiagnostics("Resource saved", "Saved resource notes updated", "Saved resource removed");
    }

    @Test
    void geocodingFailuresOmitSubmittedZipAndProviderContent() {
        server.expect(anything()).andRespond(withStatus(HttpStatus.BAD_GATEWAY).body(BODY));
        server.expect(anything()).andRespond(withSuccess(
                "[{\"lat\":\"invalid-marker\",\"lon\":\"-73.5678\"}]", MediaType.APPLICATION_JSON));
        var time = new java.util.concurrent.atomic.AtomicLong();
        var geo = new GeocodingService(builder.build(), "synthetic-agent",
                new ProviderGate<>(ProviderGate.Provider.NOMINATIM, 0, 1000, 1, 0, 0, 2000,
                        () -> java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(time.get()), java.time.Clock.systemUTC()));
        for (String zip : List.of("12345", "54321")) {
            time.addAndGet(1000);
            assertThatThrownBy(() -> geo.getCoordinatesForZipCode(zip))
                    .isInstanceOf(GeocodingService.GeocodingServiceUnavailableException.class);
        }
        assertDiagnostics("NOMINATIM outbound attempt", "Geocoding request failed", "NOMINATIM lookup failed",
                "NOMINATIM outbound attempt", "Geocoding API returned invalid coordinates", "NOMINATIM lookup failed");
    }

    @Test
    void vaFailuresExposeOnlySafeStatusAndFailureKind() {
        server.expect(anything()).andRespond(withStatus(HttpStatus.FORBIDDEN).body(BODY));
        server.expect(anything()).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).body(BODY));
        server.expect(anything()).andRespond(withException(new IOException("transport-marker " + BODY)));
        var client = new VaFacilitiesClient(builder.build(), KEY);
        assertThatThrownBy(() -> client.searchFacilities(40.1234, -73.5678, "health", 25))
                .isInstanceOf(VaFacilitiesClient.VaFacilitiesConfigurationException.class);
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> client.searchFacilities(40.1234, -73.5678, "health", 25))
                    .isInstanceOf(VaFacilitiesClient.VaFacilitiesServiceUnavailableException.class);
        }
        assertDiagnostics("VA outbound attempt", "VA Facilities authentication rejected (HTTP 403)", "VA lookup failed",
                "VA outbound attempt", "VA Facilities request failed (HTTP 503)", "VA lookup failed",
                "VA outbound attempt", "VA Facilities request failed", "VA lookup failed");
    }
}
