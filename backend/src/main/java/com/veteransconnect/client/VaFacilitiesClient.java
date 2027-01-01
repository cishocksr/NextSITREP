package com.veteransconnect.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * HTTP client for the VA Facilities API (Lighthouse).
 */
@Service
@Slf4j
public class VaFacilitiesClient {

    public static final String SOURCE_API = "VA_FACILITIES";
    private static final Set<String> SUPPORTED_FACILITY_TYPES = Set.of("health", "benefits", "vet_center");
    private static final int PER_PAGE = 20;

    private final RestClient restClient;
    private final String apiKey;
    private record Query(double latitude, double longitude, String type, int radius, int perPage) {}
    private final ProviderGate<Query, List<VaFacility>> gate;

    @Autowired
    public VaFacilitiesClient(
            RestClient.Builder restClientBuilder,
            @Value("${va.api.base-url}") String baseUrl,
            @Value("${va.api.key:}") String apiKey,
            @Value("${va.api.connect-timeout-ms:2000}") int connectTimeoutMs,
            @Value("${va.api.read-timeout-ms:5000}") int readTimeoutMs,
            @Value("${va.api.requests-per-minute:45}") int budget,
            @Value("${va.api.account-requests-per-minute:9}") int accountBudget,
            @Value("${va.api.max-concurrent:4}") int concurrency) {
        this(
                restClientBuilder
                        .requestFactory(ProviderTransport.create(connectTimeoutMs, readTimeoutMs))
                        .baseUrl(baseUrl)
                        .defaultHeader("Accept", "application/json")
                        .build(),
                apiKey, ProviderGate.va(budget, accountBudget, concurrency)
        );
    }

    VaFacilitiesClient(RestClient restClient, String apiKey) {
        this(restClient, apiKey, ProviderGate.va(45, 9, 4));
    }

    private VaFacilitiesClient(RestClient restClient, String apiKey, ProviderGate<Query, List<VaFacility>> gate) {
        this.gate = gate;
        this.restClient = restClient;
        this.apiKey = apiKey;
    }

    List<VaFacility> searchFacilities(double lat, double lon, String type, int radius) {
        return searchFacilities(lat, lon, type, radius, "internal");
    }

    public List<VaFacility> searchFacilities(
            double latitude,
            double longitude,
            String facilityType,
            int radiusMiles,
            String account) {

        if (!SUPPORTED_FACILITY_TYPES.contains(facilityType)) {
            throw new IllegalArgumentException("Unsupported VA facility type: " + facilityType);
        }

        validateApiKey();
        Query query = new Query(latitude == 0 ? 0 : latitude, longitude == 0 ? 0 : longitude,
                facilityType, radiusMiles, PER_PAGE);
        return gate.get(query, account.strip().toLowerCase(java.util.Locale.ROOT), () -> fetch(query));
    }

    private List<VaFacility> fetch(Query query) {

        try {
            VaApiResponse response = gate.protect(restClient.get()
                    .uri(uriBuilder -> {
                        var builder = uriBuilder
                                .path("/services/va_facilities/v1/facilities")
                                .queryParam("lat", query.latitude())
                                .queryParam("long", query.longitude())
                                .queryParam("radius", query.radius())
                                .queryParam("type", query.type())
                                .queryParam("per_page", query.perPage());
                        return builder.build();
                    })
                    .header("apikey", apiKey)
                    .retrieve())
                    .body(VaApiResponse.class);

            if (response == null || response.data() == null) {
                log.warn("VA API returned null/empty response");
                throw new VaFacilitiesServiceUnavailableException("VA Facilities unavailable. Please try again later.");
            }

            Map<String, Double> distanceMap = Collections.emptyMap();
            if (response.meta() != null && response.meta().distances() != null) {
                distanceMap = response.meta().distances().stream()
                        .filter(d -> d != null && d.id() != null)
                        .collect(Collectors.toMap(
                                VaDistance::id,
                                d -> d.distance() != null ? d.distance() : 0.0,
                                (first, ignored) -> first
                        ));
            }

            final Map<String, Double> finalDistanceMap = distanceMap;
            var facilities = response.data().stream()
                    .filter(f -> f != null && f.id() != null && !f.id().isBlank())
                    .map(f -> f.withDistance(finalDistanceMap.getOrDefault(f.id(), 0.0)))
                    .toList();
            if (!response.data().isEmpty() && facilities.isEmpty()) throw new ProviderGate.Unavailable();
            return facilities;

        } catch (RestClientResponseException e) {
            if (e.getResponseHeaders() != null) gate.observe(e.getStatusCode(), e.getResponseHeaders());
            if (e.getStatusCode() == HttpStatus.UNAUTHORIZED || e.getStatusCode() == HttpStatus.FORBIDDEN) {
                log.error("VA Facilities authentication rejected (HTTP {})", e.getStatusCode().value());
                throw new VaFacilitiesConfigurationException(
                        "VA Facilities API key is missing or invalid. Set VA_API_KEY and restart the backend.");
            }

            log.error("VA Facilities request failed (HTTP {})", e.getStatusCode().value());
            throw new VaFacilitiesServiceUnavailableException(
                    "VA Facilities API is unavailable; please try again later.");
        } catch (RestClientException e) {
            log.error("VA Facilities request failed");
            throw new VaFacilitiesServiceUnavailableException(
                    "VA Facilities API is unavailable; please try again later.");
        }
    }

    private void validateApiKey() {
        if (apiKey == null
                || apiKey.isBlank()
                || "your-va-api-key-here".equals(apiKey)
                || "your_va_api_key_here".equals(apiKey)) {
            throw new VaFacilitiesConfigurationException(
                    "VA Facilities API key is missing or invalid. Set VA_API_KEY and restart the backend.");
        }
    }

    public static class VaFacilitiesConfigurationException extends RuntimeException {
        public VaFacilitiesConfigurationException(String message) {
            super(message);
        }
    }

    public static class VaFacilitiesServiceUnavailableException extends RuntimeException {
        public VaFacilitiesServiceUnavailableException(String message) {
            super(message);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaApiResponse(
            @JsonProperty("data") List<VaFacility> data,
            @JsonProperty("meta") VaMeta meta
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaMeta(
            @JsonProperty("distances") List<VaDistance> distances
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaDistance(
            @JsonProperty("id") String id,
            @JsonProperty("distance") Double distance
    ) {}

    /**
     * Represents a single VA facility from the API response.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaFacility(
            @JsonProperty("id") String id,
            @JsonProperty("attributes") VaFacilityAttributes attributes,
            Double distanceMiles
    ) {
        @com.fasterxml.jackson.annotation.JsonCreator
        public static VaFacility create(
                @JsonProperty("id") String id,
                @JsonProperty("attributes") VaFacilityAttributes attributes) {
            return new VaFacility(id, attributes, null);
        }

        public VaFacility withDistance(Double distance) {
            return new VaFacility(this.id, this.attributes, distance);
        }

        public String name() {
            return attributes != null ? attributes.name() : null;
        }

        public String facilityType() {
            return attributes != null ? attributes.facilityType() : null;
        }

        public String phone() {
            if (attributes == null || attributes.phone() == null) return null;
            return attributes.phone().main();
        }

        public String website() {
            return attributes != null ? attributes.website() : null;
        }

        public String address1() {
            if (attributes == null || attributes.address() == null) return null;
            VaPhysicalAddress physical = attributes.address().physical();
            return physical != null ? physical.address1() : null;
        }

        public String city() {
            if (attributes == null || attributes.address() == null) return null;
            VaPhysicalAddress physical = attributes.address().physical();
            return physical != null ? physical.city() : null;
        }

        public String state() {
            if (attributes == null || attributes.address() == null) return null;
            VaPhysicalAddress physical = attributes.address().physical();
            return physical != null ? physical.state() : null;
        }

        public String zipCode() {
            if (attributes == null || attributes.address() == null) return null;
            VaPhysicalAddress physical = attributes.address().physical();
            if (physical == null || physical.zip() == null) return null;
            return physical.zip().length() > 5 ? physical.zip().substring(0, 5) : physical.zip();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaFacilityAttributes(
            @JsonProperty("name") String name,
            @JsonProperty("facility_type")
            @JsonAlias("facilityType")
            String facilityType,
            @JsonProperty("classification") String classification,
            @JsonProperty("address") VaAddress address,
            @JsonProperty("phone") VaPhone phone,
            @JsonProperty("website") String website
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaAddress(
            @JsonProperty("physical") VaPhysicalAddress physical
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaPhysicalAddress(
            @JsonProperty("address_1")
            @JsonAlias("address1")
            String address1,
            @JsonProperty("city") String city,
            @JsonProperty("state") String state,
            @JsonProperty("zip") String zip
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VaPhone(
            @JsonProperty("main") String main
    ) {}
}
