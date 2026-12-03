package com.company.chatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Three independent request limits on the chat endpoint (the only one that can call the LLM), plus limits on the
 * login and signup endpoints. Each value is requests per minute; 0 disables that limit. All counters are in memory.
 */
@ConfigurationProperties(prefix = "rate-limit")
public class RateLimitProperties {

    private boolean enabled = true;
    /** Per authenticated user (the assignment's 10 requests/minute/user). */
    private int requestsPerMinute = 10;
    /** Per client IP address, whichever accounts it uses. */
    private int ipRequestsPerMinute = 20;
    /** Whole application (all users and IPs together). */
    private int globalRequestsPerMinute = 30;
    /** Login + signup requests per client IP address. */
    private int authIpRequestsPerMinute = 10;
    /** Login attempts per e-mail address within {@link #loginWindowMinutes}. */
    private int loginAttemptsPerEmail = 10;
    private int loginWindowMinutes = 15;
    /** Upper bound on buckets kept per keyed limiter (bounded memory). */
    private int maxTrackedKeys = 10_000;
    /**
     * Request header holding the client address set by the platform's edge proxy (production: {@code X-Real-IP} on
     * Railway). Empty: the connection address is used. Only a single, valid IP literal is accepted.
     */
    private String clientIpHeader = "";

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getRequestsPerMinute() { return requestsPerMinute; }
    public void setRequestsPerMinute(int requestsPerMinute) { this.requestsPerMinute = requestsPerMinute; }
    public int getIpRequestsPerMinute() { return ipRequestsPerMinute; }
    public void setIpRequestsPerMinute(int v) { this.ipRequestsPerMinute = v; }
    public int getGlobalRequestsPerMinute() { return globalRequestsPerMinute; }
    public void setGlobalRequestsPerMinute(int v) { this.globalRequestsPerMinute = v; }
    public int getAuthIpRequestsPerMinute() { return authIpRequestsPerMinute; }
    public void setAuthIpRequestsPerMinute(int v) { this.authIpRequestsPerMinute = v; }
    public int getLoginAttemptsPerEmail() { return loginAttemptsPerEmail; }
    public void setLoginAttemptsPerEmail(int v) { this.loginAttemptsPerEmail = v; }
    public int getLoginWindowMinutes() { return loginWindowMinutes; }
    public void setLoginWindowMinutes(int v) { this.loginWindowMinutes = v; }
    public int getMaxTrackedKeys() { return maxTrackedKeys; }
    public void setMaxTrackedKeys(int v) { this.maxTrackedKeys = v; }
    public String getClientIpHeader() { return clientIpHeader; }
    public void setClientIpHeader(String v) { this.clientIpHeader = v == null ? "" : v.trim(); }
}
