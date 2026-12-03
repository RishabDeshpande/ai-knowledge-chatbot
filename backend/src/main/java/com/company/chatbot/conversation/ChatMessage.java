package com.company.chatbot.conversation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

@Entity
@Table(name = "chat_message", indexes = @Index(name = "idx_message_conversation", columnList = "conversationId,id"))
public class ChatMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private String conversationId;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MessageRole role;
    @Column(columnDefinition = "TEXT", nullable = false)
    private String content;
    /** ANSWERED, NOT_FOUND, BUDGET_EXCEEDED (assistant messages only). */
    private String status;
    /** Comma-separated source file names. */
    private String sources;
    private String requestId;
    private Integer inputTokens;
    private Integer outputTokens;
    private Integer totalTokens;
    private Double estimatedCost;
    private Instant createdAt;
    /** Claim verification of an assistant answer (JSON), shown in the inspector; null when not verified. */
    @Column(columnDefinition = "TEXT")
    private String verificationJson;

    /** Separates an answer from the verification note the policy appended to it. */
    public static final String VERIFICATION_NOTE_SEPARATOR = "\n\nVerification note";

    protected ChatMessage() { }

    public static ChatMessage user(String conversationId, String content, String requestId) {
        ChatMessage m = new ChatMessage();
        m.conversationId = conversationId;
        m.role = MessageRole.USER;
        m.content = content;
        m.requestId = requestId;
        m.createdAt = Instant.now();
        return m;
    }

    public static ChatMessage assistant(String conversationId, String content, String status, List<String> sources,
                                        String requestId, Integer in, Integer out, Double cost) {
        ChatMessage m = new ChatMessage();
        m.conversationId = conversationId;
        m.role = MessageRole.ASSISTANT;
        m.content = content;
        m.status = status;
        m.sources = String.join(",", sources);
        m.requestId = requestId;
        m.inputTokens = in;
        m.outputTokens = out;
        m.totalTokens = (in == null || out == null) ? null : in + out;
        m.estimatedCost = cost;
        m.createdAt = Instant.now();
        return m;
    }

    public static ChatMessage assistant(String conversationId, String content, String status, List<String> sources,
                                        String requestId, Integer in, Integer out, Double cost, String verificationJson) {
        ChatMessage m = assistant(conversationId, content, status, sources, requestId, in, out, cost);
        m.verificationJson = verificationJson;
        return m;
    }

    /**
     * The text replayed to the LLM as conversation history: the answer without an appended verification note, so
     * the note costs no history tokens on later turns.
     */
    public String dialogueContent() {
        if (role == MessageRole.ASSISTANT && content != null) {
            int i = content.indexOf(VERIFICATION_NOTE_SEPARATOR);
            if (i >= 0) {
                return content.substring(0, i);
            }
        }
        return content;
    }

    /** Whether this message is part of the dialogue that may be replayed to the LLM as history. */
    public boolean isDialogue() {
        return role == MessageRole.USER || "ANSWERED".equals(status) || "NOT_FOUND".equals(status);
    }

    public List<String> sourceList() {
        if (sources == null || sources.isBlank()) {
            return List.of();
        }
        return Arrays.stream(sources.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    public Long getId() { return id; }
    public String getConversationId() { return conversationId; }
    public MessageRole getRole() { return role; }
    public String getContent() { return content; }
    public String getStatus() { return status; }
    public String getRequestId() { return requestId; }
    public Integer getInputTokens() { return inputTokens; }
    public Integer getOutputTokens() { return outputTokens; }
    public Integer getTotalTokens() { return totalTokens; }
    public Double getEstimatedCost() { return estimatedCost; }
    public Instant getCreatedAt() { return createdAt; }
    public String getVerificationJson() { return verificationJson; }
}
