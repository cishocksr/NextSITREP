package com.veteransconnect.config;

import org.springframework.core.env.Environment;

import java.net.URI;
import java.util.List;

/** Validate resolved origins before constructing HTTP clients. Never include values in errors. */
public final class ProviderSettings {
    private ProviderSettings() {}

    public static String vaKey(Environment env) {
        return env.getProperty(env.matchesProfiles("prod") ? "va.production.key" : "va.api.key", "");
    }

    public static boolean usableKey(String key) {
        return key != null && key.matches("[!-~]+")
                && !key.equalsIgnoreCase("your-va-api-key-here")
                && !key.equalsIgnoreCase("your_va_api_key_here");
    }

    static void validate(Environment env, List<String> errors) {
        try {
            boolean production = env.matchesProfiles("prod");
            boolean local = env.matchesProfiles("local", "test");
            String va = env.getProperty("va.api.base-url", "");
            String expected = production ? "https://api.va.gov" : "https://sandbox-api.va.gov";
            String key = vaKey(env);
            boolean stub = local && loopback(va) && "stub-only".equals(key);
            if (!stub && (!expected.equals(va) || "stub-only".equals(key))) {
                errors.add("VA_API_BASE_URL must match the selected environment");
            }
            if (!local && (!usableKey(key) || "stub-only".equals(key))) {
                errors.add((production ? "VA_PRODUCTION_KEY" : "VA_API_KEY") + " is required and must be valid");
            }
            if (production && usableKey(env.getProperty("va.api.key", ""))) {
                errors.add("Remove the sandbox VA_API_KEY from production");
            }
            if (!production && !env.getProperty("va.production.key", "").isEmpty()) {
                errors.add("VA_PRODUCTION_KEY is restricted to production");
            }

            String geo = env.getProperty("geocoding.nominatim.base-url", "");
            if (!httpsOrigin(geo) && !(local && loopback(geo))) {
                errors.add("Geocoding requires a clean HTTPS origin");
            }
            if (!local && !"true".equalsIgnoreCase(env.getProperty("geocoding.nominatim.cache-enabled"))) {
                errors.add("Deployed geocoding requires caching");
            }
            String agent = env.getProperty("geocoding.nominatim.user-agent", "");
            if (!agent.matches("NextSITREP/[0-9]+(?:\\.[0-9]+)* \\(\\+https://[!-~]+\\)")
                    || !contactUrl(agent.substring(agent.indexOf('+') + 1, agent.length() - 1))) {
                errors.add("GEOCODING_USER_AGENT must identify NextSITREP with an HTTPS contact URL");
            }
        } catch (IllegalArgumentException ignored) {
            errors.add("Invalid provider configuration");
        }
    }

    private static boolean loopback(String value) {
        if (!value.matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}")) return false;
        return URI.create(value).getPort() <= 65535;
    }

    private static boolean httpsOrigin(String value) {
        URI uri = URI.create(value);
        return contactUrl(value) && uri.getRawPath().isEmpty()
                && uri.getPort() != 0 && uri.getPort() <= 65535
                && uri.getRawAuthority().equals(uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort()));
    }

    private static boolean contactUrl(String value) {
        URI uri = URI.create(value);
        return "https".equals(uri.getScheme()) && uri.getHost() != null
                && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }
}
