package com.company.chatbot.evaluation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Compares a candidate run with a baseline run on the cases both contain, metric by metric, with the configured
 * tolerances ({@link EvaluationProperties.Regression}).
 */
public final class RunComparison {

    public enum Verdict { PASS, REGRESSION, NOT_COMPARABLE }

    public record RunRef(String id, String label, String mode, String split, String status, String createdAt,
                         String datasetVersion, String provider, String model) { }

    /**
     * @param higherIsBetter direction of improvement
     * @param tolerance      allowed worsening before it counts as a regression (fraction, % or ms; see unit)
     */
    public record MetricDelta(String group, String metric, Double baseline, Double candidate, Double delta,
                              boolean higherIsBetter, double tolerance, String unit, boolean regression) { }

    public record CaseChange(String caseId, String category, String baselineOutcome, String candidateOutcome,
                             String candidateReasons) { }

    public record ConfigChange(String key, String baseline, String candidate) { }

    public record Result(RunRef baseline, RunRef candidate, Verdict verdict, List<String> regressedGroups,
                         List<String> warnings, int commonCases, List<String> onlyInBaseline,
                         List<String> onlyInCandidate, List<ConfigChange> configChanges, List<MetricDelta> metrics,
                         List<CaseChange> caseRegressions, List<CaseChange> caseImprovements) { }

    private static final ObjectMapper JSON = new ObjectMapper();

    private RunComparison() { }

    public static Result compare(EvalRun base, List<EvalResult> baseResults, EvalRun cand, List<EvalResult> candResults,
                                 EvaluationProperties.Regression tol) {
        List<String> warnings = new ArrayList<>();
        Map<String, EvalResult> b = baseResults.stream().collect(Collectors.toMap(EvalResult::getCaseId, Function.identity(), (x, y) -> x));
        Map<String, EvalResult> c = candResults.stream().collect(Collectors.toMap(EvalResult::getCaseId, Function.identity(), (x, y) -> x));
        Set<String> common = new TreeSet<>(b.keySet());
        common.retainAll(c.keySet());
        List<String> onlyBase = b.keySet().stream().filter(k -> !c.containsKey(k)).sorted().toList();
        List<String> onlyCand = c.keySet().stream().filter(k -> !b.containsKey(k)).sorted().toList();

        if (!Objects.equals(base.getDatasetSha256(), cand.getDatasetSha256())) {
            warnings.add("The runs used different dataset contents (" + base.getDatasetVersion() + " vs " + cand.getDatasetVersion()
                    + "); compared on the case ids they share, whose expectations may differ.");
        }
        if (!onlyBase.isEmpty() || !onlyCand.isEmpty()) {
            warnings.add("Only the " + common.size() + " cases present in both runs are compared.");
        }
        boolean sameMode = Objects.equals(base.getMode(), cand.getMode());
        boolean bothFull = sameMode && "FULL".equals(base.getMode());
        if (!sameMode) {
            warnings.add("Different modes (" + base.getMode() + " vs " + cand.getMode() + "): only retrieval metrics are compared;"
                    + " per-case outcomes are not, because a RETRIEVAL pass and a FULL pass judge different things.");
        }
        if (bothFull && !(Objects.equals(base.getProvider(), cand.getProvider()) && Objects.equals(base.getModel(), cand.getModel()))) {
            warnings.add("Different LLM provider/model: answer-quality differences may come from the model.");
        }
        for (EvalRun r : List.of(base, cand)) {
            if (!EvalRun.COMPLETED.equals(r.getStatus())) {
                warnings.add("Run " + r.getId() + " is " + r.getStatus() + ": its results are partial.");
            }
        }
        List<ConfigChange> configChanges = configDiff(base.getConfigJson(), cand.getConfigJson());

        RunRef baseRef = ref(base);
        RunRef candRef = ref(cand);
        if (common.isEmpty()) {
            warnings.add("The runs have no case in common.");
            return new Result(baseRef, candRef, Verdict.NOT_COMPARABLE, List.of(), warnings, 0, onlyBase, onlyCand,
                    configChanges, List.of(), List.of(), List.of());
        }
        List<EvalResult> bc = common.stream().map(b::get).toList();
        List<EvalResult> cc = common.stream().map(c::get).toList();
        RunMetrics mb = RunMetrics.compute(bc, "FULL".equals(base.getMode()));
        RunMetrics mc = RunMetrics.compute(cc, "FULL".equals(cand.getMode()));

        List<MetricDelta> m = new ArrayList<>();
        if (sameMode) {
            double passTol = bothFull ? tol.getMaxPassRateDropFullMode() : tol.getMaxPassRateDropRetrievalMode();
            m.add(rateDelta("QUALITY", "passRate", mb.counts().passRate(), mc.counts().passRate(), true, passTol));
        }
        Set<Integer> ks = new TreeSet<>(mb.retrieval().recallAtK().keySet());
        ks.retainAll(mc.retrieval().recallAtK().keySet());
        for (int k : ks) {
            m.add(rateDelta("RETRIEVAL", "recall@" + k, mb.retrieval().recallAtK().get(k), mc.retrieval().recallAtK().get(k), true, tol.getMaxRecallDrop()));
        }
        m.add(rateDelta("RETRIEVAL", "mrr", mb.retrieval().mrr(), mc.retrieval().mrr(), true, tol.getMaxMrrDrop()));
        m.add(rateDelta("RETRIEVAL", "contextRecall", mb.retrieval().contextRecall(), mc.retrieval().contextRecall(), true, tol.getMaxContextRecallDrop()));
        m.add(rateDelta("RETRIEVAL", "retrievalFailureRate", mb.retrieval().retrievalFailureRate(), mc.retrieval().retrievalFailureRate(), false, tol.getMaxRetrievalFailureRateIncrease()));
        m.add(rateDelta("ABSTENTION", "gateFalseAbstentionRate", RunMetrics.rate(mb.gate().answerableBlocked(), mb.retrieval().answerableCases()),
                RunMetrics.rate(mc.gate().answerableBlocked(), mc.retrieval().answerableCases()), false, tol.getMaxAbstentionAccuracyDrop()));
        if (bothFull && mb.answers() != null && mc.answers() != null) {
            RunMetrics.Answers ab = mb.answers();
            RunMetrics.Answers ac = mc.answers();
            m.add(rateDelta("QUALITY", "factScore", ab.factScore(), ac.factScore(), true, tol.getMaxFactScoreDrop()));
            m.add(rateDelta("QUALITY", "factPassRate", ab.factPassRate(), ac.factPassRate(), true, tol.getMaxFactScoreDrop()));
            m.add(rateDelta("QUALITY", "citationRate", ab.citationRate(), ac.citationRate(), true, tol.getMaxFactScoreDrop()));
            m.add(rateDelta("GROUNDEDNESS", "groundednessRate", ab.groundednessRate(), ac.groundednessRate(), true, tol.getMaxGroundednessDrop()));
            m.add(rateDelta("ABSTENTION", "abstentionAccuracy", ab.abstentionAccuracy(), ac.abstentionAccuracy(), true, tol.getMaxAbstentionAccuracyDrop()));
            m.add(rateDelta("ABSTENTION", "unsupportedAnswerRate", ab.unsupportedAnswerRate(), ac.unsupportedAnswerRate(), false, tol.getMaxUnsupportedAnswerRateIncrease()));
            m.add(rateDelta("ABSTENTION", "falseAbstentionRate", ab.falseAbstentionRate(), ac.falseAbstentionRate(), false, tol.getMaxFalseAbstentionRateIncrease()));
        }
        if (sameMode) {
            m.add(latencyDelta(mb.operational().latencyP95Ms(), mc.operational().latencyP95Ms(), tol));
            m.add(pctDelta("COST", "avgTokensPerCase", mb.operational().avgTokensPerCase(), mc.operational().avgTokensPerCase(), tol.getMaxTokensIncreasePct()));
            m.add(pctDelta("COST", "avgCostPerCase", mb.operational().avgCostPerCase(), mc.operational().avgCostPerCase(), tol.getMaxCostIncreasePct()));
        }

        List<CaseChange> regressions = new ArrayList<>();
        List<CaseChange> improvements = new ArrayList<>();
        for (String id : sameMode ? common : Set.<String>of()) {
            EvalResult x = b.get(id);
            EvalResult y = c.get(id);
            boolean wasOk = "PASS".equals(x.getOutcome());
            boolean isOk = "PASS".equals(y.getOutcome());
            CaseChange change = new CaseChange(id, y.getCategory(), x.getOutcome(), y.getOutcome(), y.getFailureReasons());
            if (wasOk && ("FAIL".equals(y.getOutcome()) || "ERROR".equals(y.getOutcome()))) regressions.add(change);
            if (!wasOk && isOk) improvements.add(change);
        }
        List<String> groups = m.stream().filter(MetricDelta::regression).map(MetricDelta::group).distinct().sorted().toList();
        Verdict verdict = groups.isEmpty() ? Verdict.PASS : Verdict.REGRESSION;
        return new Result(baseRef, candRef, verdict, groups, warnings, common.size(), onlyBase, onlyCand, configChanges,
                m, regressions, improvements);
    }

    /** Absolute change of a rate; a regression when it worsens by more than the tolerance (fraction). */
    static MetricDelta rateDelta(String group, String metric, Double base, Double cand, boolean higherIsBetter, double tolerance) {
        if (base == null || cand == null) {
            return new MetricDelta(group, metric, base, cand, null, higherIsBetter, tolerance, "rate", false);
        }
        double delta = RunMetrics.round(cand - base);
        double worsening = higherIsBetter ? -delta : delta;
        return new MetricDelta(group, metric, base, cand, delta, higherIsBetter, tolerance, "rate", worsening > tolerance + 1e-9);
    }

    /** Relative increase in percent; a regression when it exceeds the tolerance (%). Skipped when the baseline is 0. */
    static MetricDelta pctDelta(String group, String metric, Double base, Double cand, double tolerancePct) {
        if (base == null || cand == null || base == 0) {
            return new MetricDelta(group, metric, base, cand, null, false, tolerancePct, "%", false);
        }
        double pct = RunMetrics.round((cand - base) / base * 100.0);
        return new MetricDelta(group, metric, base, cand, pct, false, tolerancePct, "%", pct > tolerancePct + 1e-9);
    }

    /** p95 latency: a regression only when it rises by more than the % tolerance AND by more than the absolute minimum. */
    static MetricDelta latencyDelta(Long base, Long cand, EvaluationProperties.Regression tol) {
        if (base == null || cand == null) {
            return new MetricDelta("LATENCY", "latencyP95Ms", null, null, null, false, tol.getMaxLatencyP95IncreasePct(), "%", false);
        }
        double diff = cand - base;
        Double pct = base == 0 ? null : RunMetrics.round(diff / base * 100.0);
        boolean regression = diff > tol.getMinLatencyIncreaseMs() && (pct == null || pct > tol.getMaxLatencyP95IncreasePct());
        return new MetricDelta("LATENCY", "latencyP95Ms", (double) base, (double) cand, pct, false,
                tol.getMaxLatencyP95IncreasePct(), "%", regression);
    }

    private static List<ConfigChange> configDiff(String a, String b) {
        Map<String, String> x = flat(a);
        Map<String, String> y = flat(b);
        Set<String> keys = new TreeSet<>(x.keySet());
        keys.addAll(y.keySet());
        return keys.stream().filter(k -> !Objects.equals(x.get(k), y.get(k)))
                .map(k -> new ConfigChange(k, x.get(k), y.get(k))).toList();
    }

    private static Map<String, String> flat(String json) {
        Map<String, String> out = new TreeMap<>();
        if (json == null || json.isBlank()) {
            return out;
        }
        try {
            Map<String, Object> m = JSON.readValue(json, new TypeReference<Map<String, Object>>() { });
            m.forEach((k, v) -> out.put(k, String.valueOf(v)));
        } catch (Exception ignored) {
            // an unreadable snapshot only means no configuration diff is shown
        }
        return out;
    }

    private static RunRef ref(EvalRun r) {
        return new RunRef(r.getId(), r.getLabel(), r.getMode(), r.getSplit(), r.getStatus(),
                r.getCreatedAt() == null ? null : r.getCreatedAt().toString(), r.getDatasetVersion(), r.getProvider(), r.getModel());
    }
}
