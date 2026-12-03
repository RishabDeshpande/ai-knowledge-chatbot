package com.company.chatbot.evaluation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/** One evaluation run: what was run, against which dataset and configuration, its status and aggregate metrics. */
@Entity
@Table(name = "eval_run", indexes = @Index(name = "idx_eval_run_created", columnList = "createdAt"))
public class EvalRun {

    public static final String RUNNING = "RUNNING";
    public static final String COMPLETED = "COMPLETED";
    /** Stopped early by a live-run cost or LLM-call limit; the results so far are kept and scored. */
    public static final String STOPPED_LIMIT = "STOPPED_LIMIT";
    public static final String FAILED = "FAILED";
    /** The application stopped while the run was in progress. */
    public static final String INTERRUPTED = "INTERRUPTED";

    @Id
    @Column(length = 36)
    private String id;
    @Column(nullable = false)
    private Instant createdAt;
    private Instant finishedAt;
    @Column(nullable = false, length = 20)
    private String status;
    /** RETRIEVAL or FULL. */
    @Column(nullable = false, length = 20)
    private String mode;
    /** ALL, CALIBRATION or HELD_OUT. */
    @Column(nullable = false, length = 20)
    private String split;
    @Column(length = 100)
    private String label;
    @Column(length = 20)
    private String pipelineMode;
    private String datasetName;
    @Column(length = 20)
    private String datasetVersion;
    @Column(length = 64)
    private String datasetSha256;
    private String provider;
    private String model;
    /** A FULL run with a paid provider. */
    private boolean live;
    private int caseCount;
    private int completedCases;
    private int llmCalls;
    private long totalTokens;
    private double totalCost;
    @Column(columnDefinition = "TEXT")
    private String configJson;
    @Column(columnDefinition = "TEXT")
    private String metricsJson;
    @Column(length = 500)
    private String error;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }
    public String getSplit() { return split; }
    public void setSplit(String split) { this.split = split; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public String getPipelineMode() { return pipelineMode; }
    public void setPipelineMode(String pipelineMode) { this.pipelineMode = pipelineMode; }
    public String getDatasetName() { return datasetName; }
    public void setDatasetName(String datasetName) { this.datasetName = datasetName; }
    public String getDatasetVersion() { return datasetVersion; }
    public void setDatasetVersion(String datasetVersion) { this.datasetVersion = datasetVersion; }
    public String getDatasetSha256() { return datasetSha256; }
    public void setDatasetSha256(String datasetSha256) { this.datasetSha256 = datasetSha256; }
    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public boolean isLive() { return live; }
    public void setLive(boolean live) { this.live = live; }
    public int getCaseCount() { return caseCount; }
    public void setCaseCount(int caseCount) { this.caseCount = caseCount; }
    public int getCompletedCases() { return completedCases; }
    public void setCompletedCases(int completedCases) { this.completedCases = completedCases; }
    public int getLlmCalls() { return llmCalls; }
    public void setLlmCalls(int llmCalls) { this.llmCalls = llmCalls; }
    public long getTotalTokens() { return totalTokens; }
    public void setTotalTokens(long totalTokens) { this.totalTokens = totalTokens; }
    public double getTotalCost() { return totalCost; }
    public void setTotalCost(double totalCost) { this.totalCost = totalCost; }
    public String getConfigJson() { return configJson; }
    public void setConfigJson(String configJson) { this.configJson = configJson; }
    public String getMetricsJson() { return metricsJson; }
    public void setMetricsJson(String metricsJson) { this.metricsJson = metricsJson; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
}
