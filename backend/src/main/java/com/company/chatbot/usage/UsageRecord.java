package com.company.chatbot.usage;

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

/** One row per chat request (successful, blocked, rate-limited or failed). Source of truth for usage analytics. */
@Entity
@Table(name = "usage_record", indexes = {
        @Index(name = "idx_usage_user_time", columnList = "userId,createdAt"),
        @Index(name = "idx_usage_time", columnList = "createdAt"),
        @Index(name = "idx_usage_conversation", columnList = "conversationId")})
public class UsageRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private String requestId;
    private String providerRequestId;
    @Column(nullable = false)
    private String userId;
    private String conversationId;
    @Column(nullable = false)
    private Instant createdAt = Instant.now();
    private String provider;
    private String model;
    private String mode;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private RequestStatus status;
    @Enumerated(EnumType.STRING)
    private UsageSource usageSource = UsageSource.NONE;

    /** Billed (or estimated, see usageSource) token counts. */
    private int inputTokens;
    private int outputTokens;
    private int totalTokens;
    private double estimatedCost;

    /** Local-tokenizer breakdown of the prompt: where the input tokens are spent. */
    private int systemTokens;
    private int questionTokens;
    private int historyTokens;
    private int contextTokens;
    private int estimatedInputTokens;
    /** Part of outputTokens spent on hidden reasoning (reported by reasoning models), null if not reported. */
    private Integer reasoningTokens;
    /** Claim verification of the answer (null when not verified): status and claim counts. */
    @Column(length = 30)
    private String verificationStatus;
    private Integer claimsTotal;
    private Integer claimsSupported;
    private Integer claimsFlagged;

    private int chunksRetrieved;
    private int chunksUsed;
    private int chunksDeduplicated;
    private int chunksDroppedForBudget;
    private int historyMessagesUsed;
    private int historyMessagesSummarized;
    private int historyMessagesDropped;
    private int maxOutputTokens;
    private long latencyMs;
    @Column(length = 500)
    private String detail;

    public Long getId() { return id; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String v) { this.requestId = v; }
    public String getProviderRequestId() { return providerRequestId; }
    public void setProviderRequestId(String v) { this.providerRequestId = v; }
    public String getUserId() { return userId; }
    public void setUserId(String v) { this.userId = v; }
    public String getConversationId() { return conversationId; }
    public void setConversationId(String v) { this.conversationId = v; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant v) { this.createdAt = v; }
    public String getProvider() { return provider; }
    public void setProvider(String v) { this.provider = v; }
    public String getModel() { return model; }
    public void setModel(String v) { this.model = v; }
    public String getMode() { return mode; }
    public void setMode(String v) { this.mode = v; }
    public RequestStatus getStatus() { return status; }
    public void setStatus(RequestStatus v) { this.status = v; }
    public UsageSource getUsageSource() { return usageSource; }
    public void setUsageSource(UsageSource v) { this.usageSource = v; }
    public int getInputTokens() { return inputTokens; }
    public void setInputTokens(int v) { this.inputTokens = v; }
    public int getOutputTokens() { return outputTokens; }
    public void setOutputTokens(int v) { this.outputTokens = v; }
    public int getTotalTokens() { return totalTokens; }
    public void setTotalTokens(int v) { this.totalTokens = v; }
    public double getEstimatedCost() { return estimatedCost; }
    public void setEstimatedCost(double v) { this.estimatedCost = v; }
    public int getSystemTokens() { return systemTokens; }
    public void setSystemTokens(int v) { this.systemTokens = v; }
    public int getQuestionTokens() { return questionTokens; }
    public void setQuestionTokens(int v) { this.questionTokens = v; }
    public int getHistoryTokens() { return historyTokens; }
    public void setHistoryTokens(int v) { this.historyTokens = v; }
    public int getContextTokens() { return contextTokens; }
    public void setContextTokens(int v) { this.contextTokens = v; }
    public int getEstimatedInputTokens() { return estimatedInputTokens; }
    public void setEstimatedInputTokens(int v) { this.estimatedInputTokens = v; }
    public Integer getReasoningTokens() { return reasoningTokens; }
    public void setReasoningTokens(Integer v) { this.reasoningTokens = v; }
    public String getVerificationStatus() { return verificationStatus; }
    public void setVerificationStatus(String v) { this.verificationStatus = v; }
    public Integer getClaimsTotal() { return claimsTotal; }
    public void setClaimsTotal(Integer v) { this.claimsTotal = v; }
    public Integer getClaimsSupported() { return claimsSupported; }
    public void setClaimsSupported(Integer v) { this.claimsSupported = v; }
    public Integer getClaimsFlagged() { return claimsFlagged; }
    public void setClaimsFlagged(Integer v) { this.claimsFlagged = v; }
    public int getChunksRetrieved() { return chunksRetrieved; }
    public void setChunksRetrieved(int v) { this.chunksRetrieved = v; }
    public int getChunksUsed() { return chunksUsed; }
    public void setChunksUsed(int v) { this.chunksUsed = v; }
    public int getChunksDeduplicated() { return chunksDeduplicated; }
    public void setChunksDeduplicated(int v) { this.chunksDeduplicated = v; }
    public int getChunksDroppedForBudget() { return chunksDroppedForBudget; }
    public void setChunksDroppedForBudget(int v) { this.chunksDroppedForBudget = v; }
    public int getHistoryMessagesUsed() { return historyMessagesUsed; }
    public void setHistoryMessagesUsed(int v) { this.historyMessagesUsed = v; }
    public int getHistoryMessagesSummarized() { return historyMessagesSummarized; }
    public void setHistoryMessagesSummarized(int v) { this.historyMessagesSummarized = v; }
    public int getHistoryMessagesDropped() { return historyMessagesDropped; }
    public void setHistoryMessagesDropped(int v) { this.historyMessagesDropped = v; }
    public int getMaxOutputTokens() { return maxOutputTokens; }
    public void setMaxOutputTokens(int v) { this.maxOutputTokens = v; }
    public long getLatencyMs() { return latencyMs; }
    public void setLatencyMs(long v) { this.latencyMs = v; }
    public String getDetail() { return detail; }
    public void setDetail(String v) { this.detail = v == null ? null : (v.length() > 500 ? v.substring(0, 500) : v); }
}
