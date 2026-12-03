package com.company.chatbot.evaluation;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/** Continuous RAG evaluation settings ({@code app.evaluation.*}). */
@ConfigurationProperties(prefix = "app.evaluation")
public class EvaluationProperties {

    /** Versioned evaluation dataset (JSON). */
    private String dataset = "classpath:evaluation/rag-eval-dataset.json";
    /** Cut-offs reported as Recall@K (capped at the retrieval top-K). */
    private List<Integer> recallK = new ArrayList<>(List.of(1, 3, 5));
    /** Upper bound on cases in one run (protects a small container). */
    private int maxCasesPerRun = 200;
    /** Similarity thresholds tried by the calibration sweep. */
    private List<Double> sweepThresholds = new ArrayList<>(List.of(0.30, 0.35, 0.40, 0.45, 0.50, 0.55, 0.60));
    private Live live = new Live();
    private Regression regression = new Regression();

    /** A FULL run with a paid provider (anything but "local") is a live run: opt-in and bounded. */
    public static class Live {
        /** Live runs are refused unless this is true (EVAL_LIVE_ENABLED). */
        private boolean enabled = false;
        private int maxCases = 20;
        /** LLM calls per run, counting the earlier turns of follow-up cases. */
        private int maxLlmCalls = 30;
        /** Per-run cost ceiling (pricing currency). Checked up front against the worst case and during the run. */
        private double maxCost = 0.05;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMaxCases() { return maxCases; }
        public void setMaxCases(int maxCases) { this.maxCases = maxCases; }
        public int getMaxLlmCalls() { return maxLlmCalls; }
        public void setMaxLlmCalls(int maxLlmCalls) { this.maxLlmCalls = maxLlmCalls; }
        public double getMaxCost() { return maxCost; }
        public void setMaxCost(double maxCost) { this.maxCost = maxCost; }
    }

    /**
     * Tolerances for run comparison. Rates are fractions (0.05 = 5 percentage points).
     * Retrieval and the abstention gate are deterministic for a given index and configuration, so their default
     * tolerance is zero: any drop is a real change. Generated answers are not deterministic, so answer-quality
     * metrics allow a small drop (0.05 is about 2 of the ~40 answerable cases). Latency is noisy on small samples,
     * so a regression needs both a relative and an absolute increase.
     */
    public static class Regression {
        private double maxPassRateDropRetrievalMode = 0.0;
        private double maxPassRateDropFullMode = 0.05;
        private double maxRecallDrop = 0.0;
        private double maxMrrDrop = 0.0;
        private double maxContextRecallDrop = 0.0;
        private double maxRetrievalFailureRateIncrease = 0.0;
        private double maxFactScoreDrop = 0.05;
        private double maxGroundednessDrop = 0.05;
        private double maxAbstentionAccuracyDrop = 0.0;
        /** Answering when the knowledge base does not support an answer is the most harmful failure: no tolerance. */
        private double maxUnsupportedAnswerRateIncrease = 0.0;
        private double maxFalseAbstentionRateIncrease = 0.05;
        private double maxLatencyP95IncreasePct = 50.0;
        private double minLatencyIncreaseMs = 200.0;
        private double maxTokensIncreasePct = 10.0;
        private double maxCostIncreasePct = 10.0;

        public double getMaxPassRateDropRetrievalMode() { return maxPassRateDropRetrievalMode; }
        public void setMaxPassRateDropRetrievalMode(double v) { this.maxPassRateDropRetrievalMode = v; }
        public double getMaxPassRateDropFullMode() { return maxPassRateDropFullMode; }
        public void setMaxPassRateDropFullMode(double v) { this.maxPassRateDropFullMode = v; }
        public double getMaxRecallDrop() { return maxRecallDrop; }
        public void setMaxRecallDrop(double v) { this.maxRecallDrop = v; }
        public double getMaxMrrDrop() { return maxMrrDrop; }
        public void setMaxMrrDrop(double v) { this.maxMrrDrop = v; }
        public double getMaxContextRecallDrop() { return maxContextRecallDrop; }
        public void setMaxContextRecallDrop(double v) { this.maxContextRecallDrop = v; }
        public double getMaxRetrievalFailureRateIncrease() { return maxRetrievalFailureRateIncrease; }
        public void setMaxRetrievalFailureRateIncrease(double v) { this.maxRetrievalFailureRateIncrease = v; }
        public double getMaxFactScoreDrop() { return maxFactScoreDrop; }
        public void setMaxFactScoreDrop(double v) { this.maxFactScoreDrop = v; }
        public double getMaxGroundednessDrop() { return maxGroundednessDrop; }
        public void setMaxGroundednessDrop(double v) { this.maxGroundednessDrop = v; }
        public double getMaxAbstentionAccuracyDrop() { return maxAbstentionAccuracyDrop; }
        public void setMaxAbstentionAccuracyDrop(double v) { this.maxAbstentionAccuracyDrop = v; }
        public double getMaxUnsupportedAnswerRateIncrease() { return maxUnsupportedAnswerRateIncrease; }
        public void setMaxUnsupportedAnswerRateIncrease(double v) { this.maxUnsupportedAnswerRateIncrease = v; }
        public double getMaxFalseAbstentionRateIncrease() { return maxFalseAbstentionRateIncrease; }
        public void setMaxFalseAbstentionRateIncrease(double v) { this.maxFalseAbstentionRateIncrease = v; }
        public double getMaxLatencyP95IncreasePct() { return maxLatencyP95IncreasePct; }
        public void setMaxLatencyP95IncreasePct(double v) { this.maxLatencyP95IncreasePct = v; }
        public double getMinLatencyIncreaseMs() { return minLatencyIncreaseMs; }
        public void setMinLatencyIncreaseMs(double v) { this.minLatencyIncreaseMs = v; }
        public double getMaxTokensIncreasePct() { return maxTokensIncreasePct; }
        public void setMaxTokensIncreasePct(double v) { this.maxTokensIncreasePct = v; }
        public double getMaxCostIncreasePct() { return maxCostIncreasePct; }
        public void setMaxCostIncreasePct(double v) { this.maxCostIncreasePct = v; }
    }

    public String getDataset() { return dataset; }
    public void setDataset(String dataset) { this.dataset = dataset; }
    public List<Integer> getRecallK() { return recallK; }
    public void setRecallK(List<Integer> recallK) { this.recallK = recallK; }
    public int getMaxCasesPerRun() { return maxCasesPerRun; }
    public void setMaxCasesPerRun(int maxCasesPerRun) { this.maxCasesPerRun = maxCasesPerRun; }
    public List<Double> getSweepThresholds() { return sweepThresholds; }
    public void setSweepThresholds(List<Double> sweepThresholds) { this.sweepThresholds = sweepThresholds; }
    public Live getLive() { return live; }
    public void setLive(Live live) { this.live = live; }
    public Regression getRegression() { return regression; }
    public void setRegression(Regression regression) { this.regression = regression; }
}
