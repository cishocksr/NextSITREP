package com.veteransconnect.client;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Converts a US zip code into geographic coordinates (latitude/longitude)
 * using the OpenStreetMap Nominatim geocoding API.
 */
@Service
@Slf4j
public class GeocodingService {

    private static final Pattern ZIP_CODE_PATTERN = Pattern.compile("\\d{5}");

    private final RestClient restClient;
    private final String userAgent;
    private final ProviderGate<String, Coordinates> gate;

    @Autowired
    public GeocodingService(
            RestClient.Builder restClientBuilder,
            @Value("${geocoding.nominatim.base-url}") String baseUrl,
            @Value("${geocoding.nominatim.user-agent}") String userAgent,
            @Value("${geocoding.nominatim.connect-timeout-ms:2000}") int connectTimeoutMs,
            @Value("${geocoding.nominatim.read-timeout-ms:3000}") int readTimeoutMs,
            @Value("${geocoding.nominatim.cache-enabled:true}") boolean cacheEnabled) {
        this(
                restClientBuilder
                        .requestFactory(ProviderTransport.create(connectTimeoutMs, readTimeoutMs))
                        .baseUrl(baseUrl)
                        .build(),
                userAgent,
                cacheEnabled
        );
    }

    GeocodingService(RestClient restClient, String userAgent, boolean cacheEnabled) {
        this(restClient, userAgent, ProviderGate.geo(cacheEnabled));
    }

    GeocodingService(RestClient restClient, String userAgent, ProviderGate<String, Coordinates> gate) {
        if (userAgent == null || userAgent.isBlank() || userAgent.contains("\r") || userAgent.contains("\n")) {
            throw new IllegalArgumentException("Application identification is required");
        }
        this.restClient = restClient;
        this.userAgent = userAgent;
        this.gate = gate;
    }

    public static String normalizeZipCode(String zipCode) {
        if (zipCode == null) {
            throw new IllegalArgumentException("Zip code is required");
        }

        String normalized = zipCode.trim();
        if (!ZIP_CODE_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Zip code must be a 5-digit US zip code");
        }

        return normalized;
    }

    public static boolean isValidZipCode(String zipCode) {
        return zipCode != null && ZIP_CODE_PATTERN.matcher(zipCode.trim()).matches();
    }

    public record Coordinates(double latitude, double longitude) {
        @Override public String toString() { return "Coordinates[redacted]"; }
    }

    public Coordinates getCoordinatesForZipCode(String zipCode) {
        String normalizedZipCode = normalizeZipCode(zipCode);

        return gate.get(normalizedZipCode, "shared", () -> fetch(normalizedZipCode));
    }

    private Coordinates fetch(String normalizedZipCode) {
        try {
            List<NominatimResult> results = gate.protect(restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/search")
                            .queryParam("postalcode", normalizedZipCode)
                            .queryParam("country", "us")
                            .queryParam("format", "json")
                            .queryParam("limit", "1")
                            .build())
                    .header("User-Agent", userAgent)
                    .retrieve())
                    .body(new org.springframework.core.ParameterizedTypeReference<>() {});

            if (results == null) throw new ProviderGate.Unavailable();
            if (results.isEmpty()) throw new GeocodingException("No coordinates found for this ZIP code.");
            Coordinates coordinates = parseCoordinates(results.getFirst());

            log.debug("Geocoding lookup succeeded");
            return coordinates;

        } catch (RestClientException e) {
            if (e instanceof RestClientResponseException response && response.getResponseHeaders() != null) {
                gate.observe(response.getStatusCode(), response.getResponseHeaders());
            }
            log.error("Geocoding request failed");
            throw new GeocodingServiceUnavailableException(
                    "Geocoding service unavailable; please try again later");
        }
    }

    private Coordinates parseCoordinates(NominatimResult result) {
        if (result == null || result.lat() == null || result.lon() == null) {
            throw new ProviderGate.Unavailable();
        }

        try {
            double lat = Double.parseDouble(result.lat());
            double lon = Double.parseDouble(result.lon());
            if (!(Math.abs(lat) <= 90 && Math.abs(lon) <= 180)) throw new NumberFormatException();
            return new Coordinates(lat, lon);
        } catch (NumberFormatException e) {
            log.warn("Geocoding API returned invalid coordinates");
            throw new GeocodingServiceUnavailableException(
                    "Geocoding service unavailable; please try again later");
        }
    }

    private record NominatimResult(
            @com.fasterxml.jackson.annotation.JsonProperty("lat") String lat,
            @com.fasterxml.jackson.annotation.JsonProperty("lon") String lon
    ) {
        @Override public String toString() { return "NominatimResult[redacted]"; }
    }

    public static class GeocodingException extends RuntimeException {
        public GeocodingException(String message) {
            super(message);
        }
    }

    public static class GeocodingServiceUnavailableException extends RuntimeException {
        public GeocodingServiceUnavailableException(String message) {
            super(message);
        }
    }
}
