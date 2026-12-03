package com.company.chatbot.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** Sign-up, login and session settings ({@code app.auth.*}). */
@ConfigurationProperties(prefix = "app.auth")
public class AuthProperties {

    /** New accounts can be created (POST /api/auth/signup). */
    private boolean signupEnabled = true;
    /** Lifetime of a login session (absolute; logging in again starts a new one). */
    private Duration sessionTtl = Duration.ofDays(7);
    /** Older sessions of the same account are ended beyond this number (bounded storage). */
    private int maxSessionsPerUser = 10;
    /** BCrypt work factor (log2 rounds). 10 is Spring Security's default; tests lower it for speed. */
    private int bcryptStrength = 10;
    private int minPasswordLength = 8;
    /** Session cookie name. The cookie is HttpOnly, SameSite=Strict and Secure on HTTPS. */
    private String cookieName = "KC_SESSION";
    /**
     * Always mark the session cookie Secure. Without it the attribute follows the request scheme, which behind a
     * TLS-terminating proxy is only right when the proxy is trusted (RemoteIpValve). The prod profile sets it.
     */
    private boolean cookieSecure = false;

    public boolean isSignupEnabled() { return signupEnabled; }
    public void setSignupEnabled(boolean signupEnabled) { this.signupEnabled = signupEnabled; }
    public Duration getSessionTtl() { return sessionTtl; }
    public void setSessionTtl(Duration sessionTtl) { this.sessionTtl = sessionTtl; }
    public int getMaxSessionsPerUser() { return maxSessionsPerUser; }
    public void setMaxSessionsPerUser(int maxSessionsPerUser) { this.maxSessionsPerUser = maxSessionsPerUser; }
    public int getBcryptStrength() { return bcryptStrength; }
    public void setBcryptStrength(int bcryptStrength) { this.bcryptStrength = bcryptStrength; }
    public int getMinPasswordLength() { return minPasswordLength; }
    public void setMinPasswordLength(int minPasswordLength) { this.minPasswordLength = minPasswordLength; }
    public String getCookieName() { return cookieName; }
    public void setCookieName(String cookieName) { this.cookieName = cookieName; }
    public boolean isCookieSecure() { return cookieSecure; }
    public void setCookieSecure(boolean cookieSecure) { this.cookieSecure = cookieSecure; }
}
