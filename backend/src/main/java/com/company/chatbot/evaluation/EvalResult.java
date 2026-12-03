package com.company.chatbot.evaluation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * The result of one case in one run. The case's question and expectations are snapshotted with it, so results stay
 * interpretable after the dataset changes. List-valued fields are stored as JSON text.
 */
@Entity
@Table(name = "eval_result", indexes = @Index(name = "idx_eval_result_run", columnList = "runId, id"))
public class EvalResult {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, length = 36)
    private String runId;
    @Column(nullable = false, length = 20)
    private String caseId;
    @Column(nullable = false, length = 30)
    private String category;
    @Column(nullable = false, length = 20)
    private String split;
    @Column(nullable = false, length = 20)
    private String behavior;
    /** PASS, FAIL, DEFERRED or ERROR. */
    @Column(nullable = false, length = 20)
    private String outcome;
    /** NONE, RETRIEVAL, GENERATION or ERROR. */
    @Column(nullable = false, length = 20)
    private String failureStage;
    @Column(length = 500)
    private String failureReasons;
    @Column(columnDefinition = "TEXT", nullable = false)
    private String turnsJson;
    @Column(columnDefinition = "TEXT")
    private String expectationsJson;
    @Column(columnDefinition = "TEXT")
    private String answer;
    /** Claim verification of the final answer (FULL runs): status, and the per-claim results as JSON. */
    @Column(length = 30)
    private String verificationStatus;
    @Column(columnDefinition = "TEXT")
    private String verificationJson;
    @Column(length = 30)
    private String responseStatus;
    @Column(length = 500)
    private String sources;
    private boolean gateAbstained;
    private Boolean abstained;
    private Integer firstRelevantRank;
    private Double reciprocalRank;
    private Double contextRecall;
    @Column(length = 200)
    private String recallJson;
    private Double factScore;
    @Column(columnDefinition = "TEXT")
    private String checksJson;
    @Column(columnDefinition = "TEXT")
    private String retrievalJson;
    private long latencyMs;
    private int llmCalls;
    private int inputTokens;
    private int outputTokens;
    private int totalTokens;
    private double estimatedCost;
    @Column(nullable = false)
    private Instant createdAt;

    public Long getId() { return id; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public String getCaseId() { return caseId; }
    public void setCaseId(String caseId) { this.caseId = caseId; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getSplit() { return split; }
    public void setSplit(String split) { this.split = split; }
    public String getBehavior() { return behavior; }
    public void setBehavior(String behavior) { this.behavior = behavior; }
    public String getOutcome() { return outcome; }
    public void setOutcome(String outcome) { this.outcome = outcome; }
    public String getFailureStage() { return failureStage; }
    public void setFailureStage(String failureStage) { this.failureStage = failureStage; }
    public String getFailureReasons() { return failureReasons; }
    public void setFailureReasons(String failureReasons) { this.failureReasons = failureReasons; }
    public String getTurnsJson() { return turnsJson; }
    public void setTurnsJson(String turnsJson) { this.turnsJson = turnsJson; }
    public String getExpectationsJson() { return expectationsJson; }
    public void setExpectationsJson(String expectationsJson) { this.expectationsJson = expectationsJson; }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
    public String getResponseStatus() { return responseStatus; }
    public void setResponseStatus(String responseStatus) { this.responseStatus = responseStatus; }
    public String getSources() { return sources; }
    public void setSources(String sources) { this.sources = sources; }
    public boolean isGateAbstained() { return gateAbstained; }
    public void setGateAbstained(boolean gateAbstained) { this.gateAbstained = gateAbstained; }
    public Boolean getAbstained() { return abstained; }
    public void setAbstained(Boolean abstained) { this.abstained = abstained; }
    public Integer getFirstRelevantRank() { return firstRelevantRank; }
    public void setFirstRelevantRank(Integer firstRelevantRank) { this.firstRelevantRank = firstRelevantRank; }
    public Double getReciprocalRank() { return reciprocalRank; }
    public void setReciprocalRank(Double reciprocalRank) { this.reciprocalRank = reciprocalRank; }
    public Double getContextRecall() { return contextRecall; }
    public void setContextRecall(Double contextRecall) { this.contextRecall = contextRecall; }
    public String getRecallJson() { return recallJson; }
    public void setRecallJson(String recallJson) { this.recallJson = recallJson; }
    public Double getFactScore() { return factScore; }
    public void setFactScore(Double factScore) { this.factScore = factScore; }
    public String getVerificationStatus() { return verificationStatus; }
    public void setVerificationStatus(String v) { this.verificationStatus = v; }
    public String getVerificationJson() { return verificationJson; }
    public void setVerificationJson(String v) { this.verificationJson = v; }
    public String getChecksJson() { return checksJson; }
    public void setChecksJson(String checksJson) { this.checksJson = checksJson; }
    public String getRetrievalJson() { return retrievalJson; }
    public void setRetrievalJson(String retrievalJson) { this.retrievalJson = retrievalJson; }
    public long getLatencyMs() { return latencyMs; }
    public void setLatencyMs(long latencyMs) { this.latencyMs = latencyMs; }
    public int getLlmCalls() { return llmCalls; }
    public void setLlmCalls(int llmCalls) { this.llmCalls = llmCalls; }
    public int getInputTokens() { return inputTokens; }
    public void setInputTokens(int inputTokens) { this.inputTokens = inputTokens; }
    public int getOutputTokens() { return outputTokens; }
    public void setOutputTokens(int outputTokens) { this.outputTokens = outputTokens; }
    public int getTotalTokens() { return totalTokens; }
    public void setTotalTokens(int totalTokens) { this.totalTokens = totalTokens; }
    public double getEstimatedCost() { return estimatedCost; }
    public void setEstimatedCost(double estimatedCost) { this.estimatedCost = estimatedCost; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
