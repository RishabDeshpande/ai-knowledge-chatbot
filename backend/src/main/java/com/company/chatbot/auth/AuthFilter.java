package com.company.chatbot.auth;

import com.company.chatbot.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Establishes the authenticated user from the session cookie (see {@link CurrentUser}) for /api requests, and
 * rejects cross-site state-changing requests. The session cookie is SameSite=Strict, so browsers do not attach it to
 * requests started by other sites; as a second guard, a POST/PUT/PATCH/DELETE whose Origin header names another site
 * gets 403 before any work is done.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthFilter extends OncePerRequestFilter {

    private static final Set<String> UNSAFE = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final AuthService auth;
    private final AuthProperties properties;
    private final AppProperties app;

    public AuthFilter(AuthService auth, AuthProperties properties, AppProperties app) {
        this.auth = auth;
        this.properties = properties;
        this.app = app;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (UNSAFE.contains(request.getMethod().toUpperCase(Locale.ROOT)) && !originAllowed(request)) {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"status\":403,\"error\":\"CROSS_SITE_REQUEST\","
                    + "\"message\":\"Cross-site requests are not allowed\"}");
            return;
        }
        String token = sessionToken(request, properties.getCookieName());
        if (token != null) {
            auth.authenticate(token).ifPresent(id -> request.setAttribute(CurrentUser.ATTRIBUTE, id));
        }
        chain.doFilter(request, response);
    }

    /** No Origin header (same-origin GET-style navigation, curl, tests), the app's own origin, or a configured one. */
    boolean originAllowed(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return true;
        }
        if (app.getCorsAllowedOrigins().stream().anyMatch(o -> o.equalsIgnoreCase(origin.strip()))) {
            return true;
        }
        try {
            URI u = URI.create(origin.strip());
            int port = u.getPort() == -1 ? ("https".equalsIgnoreCase(u.getScheme()) ? 443 : 80) : u.getPort();
            return request.getScheme().equalsIgnoreCase(u.getScheme())
                    && request.getServerName().equalsIgnoreCase(u.getHost())
                    && request.getServerPort() == port;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String sessionToken(HttpServletRequest request, String cookieName) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (cookieName.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                return c.getValue();
            }
        }
        return null;
    }
}
