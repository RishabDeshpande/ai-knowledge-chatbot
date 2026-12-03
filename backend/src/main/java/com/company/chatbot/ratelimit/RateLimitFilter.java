package com.company.chatbot.ratelimit;

import com.company.chatbot.auth.CurrentUser;
import com.company.chatbot.config.RateLimitProperties;
import com.company.chatbot.usage.UsageService;
import com.company.chatbot.web.ClientIdentity;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * Applies the rate limits before any controller work, so a rejected request never reaches retrieval, the budget
 * check or the LLM:
 * <ul>
 *   <li>{@code POST /api/chat}: per client IP, per authenticated user, then global (see {@link RateLimitService});</li>
 *   <li>{@code POST /api/auth/login} and {@code /signup}: per client IP.</li>
 * </ul>
 * Runs after {@code AuthFilter}, so the per-user limit is keyed by the server-side session identity, never by a header.
 * Rate limits and the daily token/cost budgets are independent controls.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Set<String> AUTH_PATHS = Set.of("/api/auth/login", "/api/auth/signup");

    private final RateLimitService rateLimits;
    private final UsageService usage;
    private final RateLimitProperties properties;

    public RateLimitFilter(RateLimitService rateLimits, UsageService usage, RateLimitProperties properties) {
        this.rateLimits = rateLimits;
        this.usage = usage;
        this.properties = properties;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !("POST".equalsIgnoreCase(request.getMethod()) && ("/api/chat".equals(path) || AUTH_PATHS.contains(path)));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String ip = ClientIdentity.clientIp(request, properties.getClientIpHeader());
        if (AUTH_PATHS.contains(request.getRequestURI())) {
            RateLimitService.Admission a = rateLimits.admitAuth(ip);
            if (a.allowed()) {
                chain.doFilter(request, response);
            } else {
                reject(response, a, "Too many login or sign-up attempts from your network address: the limit is "
                        + a.limit() + " per minute.");
            }
            return;
        }
        String user = CurrentUser.userId(request);
        RateLimitService.Admission a = rateLimits.admitChat(ip, user);
        response.setHeader("X-RateLimit-Limit", String.valueOf(a.userLimit()));
        if (a.allowed()) {
            if (a.userRemaining() >= 0) {
                response.setHeader("X-RateLimit-Remaining", String.valueOf(a.userRemaining()));
            }
            chain.doFilter(request, response);
            return;
        }
        if (user != null) {
            usage.recordRateLimited(user, describe(a.rejectedBy()));   // anonymous rejections are not stored
        }
        String message = switch (a.rejectedBy()) {
            case PER_USER -> "Too many requests: the limit is " + a.limit() + " chat requests per minute per user.";
            case PER_IP -> "Too many requests from your network address: the limit is " + a.limit() + " chat requests per minute.";
            default -> "The service is receiving too many requests overall (limit " + a.limit()
                    + " chat requests per minute). Please try again shortly.";
        };
        reject(response, a, message);
    }

    private static void reject(HttpServletResponse response, RateLimitService.Admission a, String message) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("X-RateLimit-Remaining", "0");
        response.setHeader("Retry-After", String.valueOf(a.retryAfterSeconds()));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"status\":429,\"error\":\"RATE_LIMITED\",\"limit\":\"" + a.rejectedBy().name()
                + "\",\"message\":\"" + message + " Try again in " + a.retryAfterSeconds() + " seconds.\","
                + "\"retryAfterSeconds\":" + a.retryAfterSeconds() + "}");
    }

    private static String describe(RateLimitService.Scope scope) {
        return switch (scope) {
            case PER_USER -> "Rejected by the per-user rate limit";
            case PER_IP -> "Rejected by the per-IP rate limit";
            case GLOBAL -> "Rejected by the global rate limit";
            default -> "Rejected by a rate limit";
        };
    }
}
