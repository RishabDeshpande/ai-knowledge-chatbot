package com.company.chatbot.conversation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "conversation", indexes = @Index(name = "idx_conversation_user", columnList = "userId,updatedAt"))
public class Conversation {

    @Id
    private String id;
    @Column(nullable = false)
    private String userId;
    private String title;
    /** Rolling summary of messages that fell out of the recent-message window. */
    @Column(columnDefinition = "TEXT")
    private String summary;
    private Instant createdAt;
    private Instant updatedAt;

    protected Conversation() { }

    public Conversation(String id, String userId, String title) {
        this.id = id;
        this.userId = userId;
        this.title = title;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public void touch() { this.updatedAt = Instant.now(); }

    public String getId() { return id; }
    public String getUserId() { return userId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
