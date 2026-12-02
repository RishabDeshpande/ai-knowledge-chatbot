package com.company.chatbot.ratelimit;

import com.company.chatbot.usage.UsageService;
import com.company.chatbot.web.ClientIdentity;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Applies the per-minute rate limit to the chat endpoint (the only endpoint that can call the LLM).
 * Runs before the controller, i.e. before the budget check: the two controls are independent.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimitService rateLimits;
    private final UsageService usage;

    public RateLimitFilter(RateLimitService rateLimits, UsageService usage) {
        this.rateLimits = rateLimits;
        this.usage = usage;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !("POST".equalsIgnoreCase(request.getMethod()) && "/api/chat".equals(request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String user = ClientIdentity.resolve(request);
        RateLimitService.Result r = rateLimits.tryConsume(user);
        response.setHeader("X-RateLimit-Limit", String.valueOf(r.limit()));
        if (r.allowed()) {
            response.setHeader("X-RateLimit-Remaining", String.valueOf(r.remaining()));
            chain.doFilter(request, response);
            return;
        }
        usage.recordRateLimited(user);
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("X-RateLimit-Remaining", "0");
        response.setHeader("Retry-After", String.valueOf(r.retryAfterSeconds()));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"status\":429,\"error\":\"RATE_LIMITED\",\"message\":\"Too many requests: the limit is "
                + r.limit() + " chat requests per minute. Try again in " + r.retryAfterSeconds() + " seconds.\","
                + "\"retryAfterSeconds\":" + r.retryAfterSeconds() + "}");
    }
}
