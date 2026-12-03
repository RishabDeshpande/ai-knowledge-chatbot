package com.company.chatbot.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * A login session. Only the SHA-256 hash of the session token is stored: a copy of the database (for example a backup)
 * does not contain usable session tokens. Sessions persist across restarts and end at logout or expiry.
 */
@Entity
@Table(name = "user_session", indexes = {
        @Index(name = "idx_session_user", columnList = "userId"),
        @Index(name = "idx_session_expires", columnList = "expiresAt")})
public class UserSession {

    @Id
    @Column(length = 64)
    private String tokenHash;
    @Column(nullable = false, length = 40)
    private String userId;
    @Column(nullable = false)
    private Instant createdAt;
    @Column(nullable = false)
    private Instant expiresAt;

    protected UserSession() { }

    UserSession(String tokenHash, String userId, Instant createdAt, Instant expiresAt) {
        this.tokenHash = tokenHash;
        this.userId = userId;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    public String getTokenHash() { return tokenHash; }
    public String getUserId() { return userId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }
}
