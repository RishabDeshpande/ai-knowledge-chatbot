package com.company.chatbot.evaluation;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class RunMetricsAndComparisonTest {

    static EvalResult result(String caseId, String behavior, String outcome, String stage, String reasons) {
        EvalResult r = new EvalResult();
        r.setRunId("r");
        r.setCaseId(caseId);
        r.setCategory(caseId.startsWith("II") ? "INSUFFICIENT_INFO" : "SINGLE_FACT");
        r.setSplit("HELD_OUT");
        r.setBehavior(behavior);
        r.setOutcome(outcome);
        r.setFailureStage(stage);
        r.setFailureReasons(reasons);
        r.setTurnsJson("[]");
        r.setCreatedAt(Instant.now());
        return r;
    }

    static EvalResult answerable(String id, String outcome, int rank, double context, Boolean abstained, Double factScore, String reasons) {
        EvalResult r = result(id, "ANSWER", outcome, "PASS".equals(outcome) ? "NONE" : "GENERATION", reasons);
        r.setFirstRelevantRank(rank == 0 ? null : rank);
        r.setReciprocalRank(rank == 0 ? 0.0 : 1.0 / rank);
        r.setContextRecall(context);
        r.setRecallJson("{\"1\":" + (rank == 1 ? 1.0 : 0.0) + ",\"3\":" + (rank >= 1 && rank <= 3 ? 1.0 : 0.0) + "}");
        r.setAbstained(abstained);
        r.setFactScore(factScore);
        return r;
    }

    @Test
    void aggregatesRetrievalAnswerAndOperationalMetrics() {
        List<EvalResult> rs = new ArrayList<>();
        rs.add(answerable("SF-01", "PASS", 1, 1.0, false, 1.0, null));
        rs.add(answerable("SF-02", "FAIL", 2, 1.0, false, 0.5, "FACTS_MISSING"));
        rs.add(answerable("SF-03", "FAIL", 0, 0.0, true, 0.0, "EVIDENCE_NOT_IN_CONTEXT"));
        rs.get(2).setFailureStage("RETRIEVAL");
        EvalResult declined = result("II-01", "ABSTAIN", "PASS", "NONE", null);
        declined.setGateAbstained(true);
        declined.setAbstained(true);
        EvalResult invented = result("II-02", "ABSTAIN", "FAIL", "GENERATION", "UNSUPPORTED_ANSWER,UNGROUNDED_NUMBERS");
        invented.setAbstained(false);
        rs.add(declined);
        rs.add(invented);
        long[] latency = {100, 200, 300, 400, 1000};
        for (int i = 0; i < rs.size(); i++) {
            rs.get(i).setLatencyMs(latency[i]);
            rs.get(i).setTotalTokens(100);
            rs.get(i).setLlmCalls(1);
            rs.get(i).setEstimatedCost(0.001);
        }

        RunMetrics m = RunMetrics.compute(rs, true);
        assertThat(m.counts().passed()).isEqualTo(2);
        assertThat(m.counts().failed()).isEqualTo(3);
        assertThat(m.counts().passRate()).isEqualTo(0.4);
        assertThat(m.retrieval().answerableCases()).isEqualTo(3);
        assertThat(m.retrieval().recallAtK()).containsEntry(1, 0.3333).containsEntry(3, 0.6667);
        assertThat(m.retrieval().mrr()).isEqualTo(0.5);                     // (1 + 0.5 + 0) / 3
        assertThat(m.retrieval().meanFirstRelevantRank()).isEqualTo(1.5);
        assertThat(m.retrieval().noRelevantInTopK()).isEqualTo(1);
        assertThat(m.retrieval().retrievalFailureRate()).isEqualTo(0.3333);
        assertThat(m.gate().abstainCorrect()).isEqualTo(1);
        assertThat(m.gate().deferredToLlm()).isEqualTo(1);
        RunMetrics.Answers a = m.answers();
        assertThat(a.factScore()).isEqualTo(0.5);
        assertThat(a.factPassRate()).isEqualTo(0.3333);                   // SF-01 only
        assertThat(a.falseAbstentionRate()).isEqualTo(0.3333);
        assertThat(a.unsupportedAnswerRate()).isEqualTo(0.5);
        assertThat(a.groundednessRate()).isEqualTo(0.6667);               // 2 of 3 answered responses
        assertThat(a.abstentionAccuracy()).isEqualTo(0.6);                // 2 answered + 1 declined of 5
        assertThat(m.failuresByStage()).containsEntry("GENERATION", 2L).containsEntry("RETRIEVAL", 1L);
        assertThat(m.failureReasons()).containsEntry("UNSUPPORTED_ANSWER", 1L);
        assertThat(m.operational().latencyP50Ms()).isEqualTo(300);
        assertThat(m.operational().latencyP95Ms()).isEqualTo(1000);
        assertThat(m.operational().latencyAvgMs()).isEqualTo(400.0);
        assertThat(m.operational().totalTokens()).isEqualTo(500);
        assertThat(m.operational().totalCost()).isCloseTo(0.005, within(1e-9));
        assertThat(m.byCategory().get("INSUFFICIENT_INFO").passRate()).isEqualTo(0.5);
        assertThat(RunMetrics.compute(rs, false).answers()).isNull();
    }

    @Test
    void deferredAndEmptyRunsAreHandled() {
        EvalResult deferred = result("II-01", "ABSTAIN", "DEFERRED", "NONE", "GATE_PASSED_DECISION_DEFERRED_TO_LLM");
        RunMetrics m = RunMetrics.compute(List.of(deferred), false);
        assertThat(m.counts().passRate()).isNull();                        // nothing was judged
        assertThat(m.retrieval().mrr()).isNull();
        RunMetrics empty = RunMetrics.compute(List.of(), true);
        assertThat(empty.operational().latencyP95Ms()).isNull();
        assertThat(RunMetrics.percentile(new long[]{5}, 95)).isEqualTo(5);
        assertThat(RunMetrics.percentile(new long[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, 95)).isEqualTo(10);
        assertThat(RunMetrics.percentile(new long[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, 50)).isEqualTo(5);
    }

    static EvalRun run(String id, String mode, String sha) {
        EvalRun r = new EvalRun();
        r.setId(id);
        r.setMode(mode);
        r.setSplit("ALL");
        r.setStatus(EvalRun.COMPLETED);
        r.setDatasetSha256(sha);
        r.setDatasetVersion("1.0.0");
        r.setProvider("local");
        r.setModel("m");
        r.setCreatedAt(Instant.now());
        r.setConfigJson("{\"topK\":8,\"minSimilarity\":0.4}");
        return r;
    }

    @Test
    void identicalRunsPass() {
        List<EvalResult> a = List.of(answerable("SF-01", "PASS", 1, 1.0, null, null, null), answerable("SF-02", "PASS", 2, 1.0, null, null, null));
        RunComparison.Result c = RunComparison.compare(run("a", "RETRIEVAL", "x"), a, run("b", "RETRIEVAL", "x"), a, new EvaluationProperties.Regression());
        assertThat(c.verdict()).isEqualTo(RunComparison.Verdict.PASS);
        assertThat(c.warnings()).isEmpty();
        assertThat(c.configChanges()).isEmpty();
        assertThat(c.commonCases()).isEqualTo(2);
        assertThat(c.caseRegressions()).isEmpty();
    }

    @Test
    void retrievalRegressionIsDetectedPerMetricAndPerCase() {
        List<EvalResult> base = List.of(answerable("SF-01", "PASS", 1, 1.0, null, null, null), answerable("SF-02", "PASS", 1, 1.0, null, null, null));
        List<EvalResult> cand = List.of(answerable("SF-01", "PASS", 1, 1.0, null, null, null),
                answerable("SF-02", "FAIL", 4, 0.0, null, null, "EVIDENCE_NOT_IN_CONTEXT"), answerable("SF-03", "PASS", 1, 1.0, null, null, null));
        EvalRun candRun = run("b", "RETRIEVAL", "y");
        candRun.setConfigJson("{\"topK\":8,\"minSimilarity\":0.5}");
        RunComparison.Result c = RunComparison.compare(run("a", "RETRIEVAL", "x"), base, candRun, cand, new EvaluationProperties.Regression());
        assertThat(c.verdict()).isEqualTo(RunComparison.Verdict.REGRESSION);
        assertThat(c.regressedGroups()).containsExactly("QUALITY", "RETRIEVAL");
        assertThat(c.metrics()).filteredOn(RunComparison.MetricDelta::regression).extracting(RunComparison.MetricDelta::metric)
                .contains("passRate", "recall@1", "mrr", "contextRecall", "retrievalFailureRate");
        assertThat(c.caseRegressions()).extracting(RunComparison.CaseChange::caseId).containsExactly("SF-02");
        assertThat(c.onlyInCandidate()).containsExactly("SF-03");
        assertThat(c.configChanges()).containsExactly(new RunComparison.ConfigChange("minSimilarity", "0.4", "0.5"));
        assertThat(c.warnings()).anyMatch(w -> w.contains("different dataset")).anyMatch(w -> w.contains("Only the 2 cases"));
    }

    @Test
    void tolerancesAndOperationalRules() {
        EvaluationProperties.Regression tol = new EvaluationProperties.Regression();
        // a 5-point drop is tolerated in FULL mode (non-deterministic LLM) but not a 6-point one
        assertThat(RunComparison.rateDelta("Q", "x", 0.90, 0.85, true, 0.05).regression()).isFalse();
        assertThat(RunComparison.rateDelta("Q", "x", 0.90, 0.84, true, 0.05).regression()).isTrue();
        assertThat(RunComparison.rateDelta("A", "unsupported", 0.10, 0.20, false, 0.0).regression()).isTrue();
        assertThat(RunComparison.rateDelta("A", "unsupported", 0.20, 0.10, false, 0.0).regression()).isFalse();
        assertThat(RunComparison.rateDelta("Q", "x", null, 0.5, true, 0).regression()).isFalse();
        // latency: needs both > 50 % and > 200 ms
        assertThat(RunComparison.latencyDelta(10L, 40L, tol).regression()).isFalse();        // +300 % but only 30 ms
        assertThat(RunComparison.latencyDelta(1000L, 1400L, tol).regression()).isFalse();    // +400 ms but 40 %
        assertThat(RunComparison.latencyDelta(1000L, 1600L, tol).regression()).isTrue();
        assertThat(RunComparison.pctDelta("C", "tokens", 100.0, 111.0, 10).regression()).isTrue();
        assertThat(RunComparison.pctDelta("C", "tokens", 100.0, 109.0, 10).regression()).isFalse();
        assertThat(RunComparison.pctDelta("C", "cost", 0.0, 1.0, 10).regression()).isFalse();  // no baseline cost
    }

    @Test
    void fullModeComparesAnswerQualityAndFlagsDifferences() {
        EvalResult b1 = answerable("SF-01", "PASS", 1, 1.0, false, 1.0, null);
        EvalResult b2 = result("II-01", "ABSTAIN", "PASS", "NONE", null);
        b2.setAbstained(true);
        EvalResult c1 = answerable("SF-01", "PASS", 1, 1.0, false, 1.0, null);
        EvalResult c2 = result("II-01", "ABSTAIN", "FAIL", "GENERATION", "UNSUPPORTED_ANSWER");
        c2.setAbstained(false);
        EvalRun cand = run("b", "FULL", "x");
        cand.setModel("other");
        cand.setStatus(EvalRun.STOPPED_LIMIT);
        RunComparison.Result c = RunComparison.compare(run("a", "FULL", "x"), List.of(b1, b2), cand, List.of(c1, c2), new EvaluationProperties.Regression());
        assertThat(c.regressedGroups()).contains("ABSTENTION", "QUALITY");
        assertThat(c.metrics()).extracting(RunComparison.MetricDelta::metric).contains("factScore", "groundednessRate", "unsupportedAnswerRate");
        assertThat(c.warnings()).anyMatch(w -> w.contains("provider/model")).anyMatch(w -> w.contains("STOPPED_LIMIT"));

        RunComparison.Result mixed = RunComparison.compare(run("a", "FULL", "x"), List.of(b1), run("c", "RETRIEVAL", "x"), List.of(c1), new EvaluationProperties.Regression());
        assertThat(mixed.metrics()).extracting(RunComparison.MetricDelta::group).doesNotContain("QUALITY", "LATENCY", "COST");
        assertThat(mixed.warnings()).anyMatch(w -> w.contains("only retrieval metrics"));
        assertThat(mixed.caseRegressions()).isEmpty();
        assertThat(mixed.caseImprovements()).isEmpty();

        RunComparison.Result disjoint = RunComparison.compare(run("a", "FULL", "x"), List.of(b1), run("c", "FULL", "x"), List.of(c2), new EvaluationProperties.Regression());
        assertThat(disjoint.verdict()).isEqualTo(RunComparison.Verdict.NOT_COMPARABLE);
    }
}
