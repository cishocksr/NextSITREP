package com.veteransconnect.security;

import com.veteransconnect.exception.RateLimitExceededException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.EnumMap;
import java.util.Locale;

/** Created only in the Spring Security chain, never auto-registered as a second servlet filter. */
public final class AdmissionFilter extends OncePerRequestFilter {
    private static final RequestMatcher HEALTH = path("/actuator/health");
    private static final RequestMatcher SESSION = new OrRequestMatcher(path("/api/v1/auth/csrf"), path("/api/v1/auth/logout"));
    private static final RequestMatcher AUTH = new OrRequestMatcher(path("/api/v1/auth/login"), path("/api/v1/auth/register"),
            path("/api/v1/auth/registration-email"), path("/api/v1/auth/forgot-password"),
            path("/api/v1/auth/verify-email"), path("/api/v1/auth/reset-password"));
    private static final RequestMatcher SEARCH = path("/api/v1/resources/search");

    private static RequestMatcher path(String pattern) {
        return PathPatternRequestMatcher.withDefaults().matcher(pattern);
    }

    public enum Stage { INGRESS, OPERATION }

    private enum Group {
        API(Stage.INGRESS, 3600, 240, 0, 48, 12),
        HEALTH(Stage.INGRESS, 240, 120, 0, 4, 2),
        SESSION(Stage.INGRESS, 600, 90, 0, 8, 4),
        AUTH(Stage.OPERATION, 120, 12, 0, 4, 2),
        READ(Stage.OPERATION, 1800, 180, 90, 32, 8),
        WRITE(Stage.OPERATION, 600, 90, 40, 12, 4),
        SEARCH(Stage.OPERATION, 300, 60, 20, 12, 2);

        final Stage stage;
        final int total, client, account, concurrent, perIdentity;

        Group(Stage stage, int total, int client, int account, int concurrent, int perIdentity) {
            this.stage = stage;
            this.total = total;
            this.client = client;
            this.account = account;
            this.concurrent = concurrent;
            this.perIdentity = perIdentity;
        }

        AdmissionWindow configure(Environment env) {
            String operation = name().toLowerCase(Locale.ROOT);
            String prefix = "security.admission." + operation + ".";
            int capacity = env.getProperty(prefix + "total", Integer.class, total);
            var limits = new AdmissionWindow.Limits(capacity,
                    env.getProperty(prefix + "client", Integer.class, client),
                    account == 0 ? capacity : env.getProperty(prefix + "account", Integer.class, account),
                    env.getProperty(prefix + "concurrent", Integer.class, concurrent),
                    env.getProperty(prefix + "per-identity", Integer.class, perIdentity));
            return new AdmissionWindow(operation, limits, 60_000, () -> System.nanoTime() / 1_000_000);
        }
    }

    private final Stage stage;
    private final EnumMap<Group, AdmissionWindow> windows = new EnumMap<>(Group.class);

    public AdmissionFilter(Environment env, Stage stage) {
        this.stage = stage;
        for (Group group : Group.values()) {
            if (group.stage == stage) windows.put(group, group.configure(env));
        }
    }

    @Override
    protected String getAlreadyFilteredAttributeName() {
        return AdmissionFilter.class.getName() + "." + stage;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Group group = select(request);
        AdmissionWindow window = windows.get(group);
        if (window == null) {
            chain.doFilter(request, response);
            return;
        }
        String client = client(request);
        String account = null;
        if (group.account > 0) {
            // This stage runs after authorization, using only the verified security context.
            // The principal carries the canonical stored name.
            account = SecurityContextHolder.getContext().getAuthentication().getName();
        }
        try {
            window.enter(client, account);
        } catch (RateLimitExceededException limited) {
            response.setStatus(429);
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(limited.retryAfterSeconds()));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(RateLimitExceededException.BODY);
            return;
        }
        try {
            String query = request.getQueryString();
            if (stage == Stage.INGRESS && query != null && query.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 2048) {
                response.setStatus(414);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.getWriter().write("{\"message\":\"Query too long\",\"status\":414}");
                return;
            }
            chain.doFilter(request, response);
        } finally {
            window.leave(client, account);
        }
    }

    private Group select(HttpServletRequest request) {
        if (HEALTH.matches(request)) return Group.HEALTH;
        if (SESSION.matches(request)) return Group.SESSION;
        if (stage == Stage.INGRESS) return Group.API;
        if (AUTH.matches(request)) return Group.AUTH;
        if (SEARCH.matches(request)) return Group.SEARCH;
        return switch (request.getMethod()) {
            case "GET", "HEAD", "OPTIONS" -> Group.READ;
            default -> Group.WRITE;
        };
    }

    static String client(HttpServletRequest request) {
        String address = request.getRemoteAddr();
        return address != null && address.length() <= 64 ? address : "";
    }

    static String identity(String name) {
        return name != null && name.length() <= 320 ? com.veteransconnect.validation.EmailIdentity.canonical(name) : "";
    }
}
