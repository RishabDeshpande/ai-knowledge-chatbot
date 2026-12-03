package com.company.chatbot.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A registered user. The password is stored only as a BCrypt hash, which never leaves this class through the API.
 * The id ("u:" + UUID) is the owner key of conversations, usage records, budgets and rate limits. It contains a ':',
 * which the old anonymous X-User-Id values could not, so an account can never inherit data recorded under one.
 */
@Entity
@Table(name = "app_user", indexes = @Index(name = "uk_app_user_email", columnList = "email", unique = true))
public class UserAccount {

    public static final String ID_PREFIX = "u:";

    @Id
    @Column(length = 40)
    private String id;
    /** Normalised: trimmed and lower-cased. */
    @Column(nullable = false, length = 254)
    private String email;
    @Column(nullable = false, length = 100)
    private String passwordHash;
    @Column(nullable = false)
    private Instant createdAt;
    private Instant lastLoginAt;

    protected UserAccount() { }

    public UserAccount(String email, String passwordHash) {
        this.id = ID_PREFIX + UUID.randomUUID();
        this.email = email;
        this.passwordHash = passwordHash;
        this.createdAt = Instant.now();
    }

    public String getId() { return id; }
    public String getEmail() { return email; }
    String getPasswordHash() { return passwordHash; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getLastLoginAt() { return lastLoginAt; }
    void setLastLoginAt(Instant lastLoginAt) { this.lastLoginAt = lastLoginAt; }
}
