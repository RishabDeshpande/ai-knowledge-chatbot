package com.company.chatbot.ratelimit;

import com.company.chatbot.config.RateLimitProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * Independent Bucket4j limiters (all in memory; see README "Rate limiting"):
 * <ul>
 *   <li><b>per user</b>: chat requests per authenticated account ({@code requests-per-minute}, default 10);</li>
 *   <li><b>per IP</b>: chat requests per client address, whichever accounts are used ({@code ip-requests-per-minute});</li>
 *   <li><b>global</b>: chat requests of the whole application ({@code global-requests-per-minute});</li>
 *   <li><b>auth</b>: login/signup requests per client address, and login attempts per e-mail address.</li>
 * </ul>
 * A chat request is checked per IP, then per user, then globally. A request rejected by a later limiter gets its
 * token back from the earlier ones, so every limiter counts admitted requests only and one limiter can never use up
 * another's allowance.
 */
@Service
public class RateLimitService {

    /** Kept for the per-user check (and its X-RateLimit-* headers). */
    public record Result(boolean allowed, long remaining, long retryAfterSeconds, int limit) { }

    public enum Scope { PER_IP, PER_USER, GLOBAL, AUTH_PER_IP, LOGIN_PER_EMAIL }

    /** Outcome of the chat admission: when rejected, which limiter and how long to wait. */
    public record Admission(boolean allowed, Scope rejectedBy, long limit, long retryAfterSeconds,
                            long userRemaining, long userLimit) { }

    static final String GLOBAL_KEY = "global";

    private final RateLimitProperties properties;
    private volatile KeyedRateLimiter perUser;
    private volatile KeyedRateLimiter perIp;
    private volatile KeyedRateLimiter global;
    private volatile KeyedRateLimiter authPerIp;
    private volatile KeyedRateLimiter loginPerEmail;

    public RateLimitService(RateLimitProperties properties) {
        this.properties = properties;
        build();
    }

    private void build() {
        boolean on = properties.isEnabled();
        Duration minute = Duration.ofMinutes(1);
        int max = properties.getMaxTrackedKeys();
        perUser = new KeyedRateLimiter("per-user", on ? properties.getRequestsPerMinute() : 0, minute, max);
        perIp = new KeyedRateLimiter("per-ip", on ? properties.getIpRequestsPerMinute() : 0, minute, max);
        global = new KeyedRateLimiter("global", on ? properties.getGlobalRequestsPerMinute() : 0, minute, 1);
        authPerIp = new KeyedRateLimiter("auth-per-ip", on ? properties.getAuthIpRequestsPerMinute() : 0, minute, max);
        loginPerEmail = new KeyedRateLimiter("login-per-email", on ? properties.getLoginAttemptsPerEmail() : 0,
                Duration.ofMinutes(Math.max(1, properties.getLoginWindowMinutes())), max);
    }

    /**
     * Admission of one chat request: per IP, then per user (when authenticated), then global.
     *
     * @param userId the authenticated account, or null (the request will be refused with 401 afterwards)
     */
    public Admission admitChat(String clientIp, String userId) {
        KeyedRateLimiter.Decision ip = perIp.tryConsume(clientIp);
        if (!ip.allowed()) {
            return rejected(Scope.PER_IP, ip);
        }
        if (userId == null) {
            // Not signed in: refused with 401 right after this, so it must not use up the global allowance.
            return new Admission(true, null, 0, 0, -1, perUser.limit());
        }
        KeyedRateLimiter.Decision user = perUser.tryConsume(userId);
        if (!user.allowed()) {
            perIp.refund(clientIp);
            return rejected(Scope.PER_USER, user);
        }
        KeyedRateLimiter.Decision all = global.tryConsume(GLOBAL_KEY);
        if (!all.allowed()) {
            perIp.refund(clientIp);
            perUser.refund(userId);
            return rejected(Scope.GLOBAL, all);
        }
        return new Admission(true, null, 0, 0, user.remaining(), perUser.limit());
    }

    /** Login and signup requests per client address. */
    public Admission admitAuth(String clientIp) {
        KeyedRateLimiter.Decision d = authPerIp.tryConsume(clientIp);
        return d.allowed() ? new Admission(true, null, d.limit(), 0, -1, -1) : rejected(Scope.AUTH_PER_IP, d);
    }

    /** Login attempts for one e-mail address (whatever the client address), against password guessing. */
    public Admission admitLoginAttempt(String normalizedEmail) {
        KeyedRateLimiter.Decision d = loginPerEmail.tryConsume(normalizedEmail);
        return d.allowed() ? new Admission(true, null, d.limit(), 0, -1, -1) : rejected(Scope.LOGIN_PER_EMAIL, d);
    }

    private Admission rejected(Scope scope, KeyedRateLimiter.Decision d) {
        return new Admission(false, scope, d.limit(), d.retryAfterSeconds(), 0, perUser.limit());
    }

    /** The per-user limiter alone (kept for unit tests and callers that only need it). */
    public Result tryConsume(String key) {
        KeyedRateLimiter.Decision d = perUser.tryConsume(key);
        return new Result(d.allowed(), d.remaining(), d.retryAfterSeconds(), properties.getRequestsPerMinute());
    }

    public int loginWindowMinutes() {
        return Math.max(1, properties.getLoginWindowMinutes());
    }

    /** Forget buckets that were idle for a whole period (they would be full again anyway). */
    @Scheduled(fixedDelay = 60_000)
    public void evictIdle() {
        perUser.evictIdle();
        perIp.evictIdle();
        authPerIp.evictIdle();
        loginPerEmail.evictIdle();
    }

    /** Number of buckets currently held, per limiter (for tests and diagnostics). */
    public java.util.Map<String, Integer> trackedKeys() {
        return java.util.Map.of("perUser", perUser.trackedKeys(), "perIp", perIp.trackedKeys(),
                "authPerIp", authPerIp.trackedKeys(), "loginPerEmail", loginPerEmail.trackedKeys());
    }

    /** Clears every counter and re-reads the limits from the properties (test hook). */
    public synchronized void reset() {
        build();
    }
}
