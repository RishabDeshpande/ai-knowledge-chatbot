package com.company.chatbot.evaluation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Aggregate metrics of a run, computed from its persisted case results (so a comparison can recompute them over the
 * cases two runs share). Rates are fractions in [0, 1]; a rate is null when its denominator is zero.
 *
 * @param answers null for RETRIEVAL runs: no answer was generated, so answer quality cannot be measured
 */
public record RunMetrics(Counts counts, Retrieval retrieval, Gate gate, Answers answers,
                         Map<String, Long> failuresByStage, Map<String, Long> failureReasons, Operational operational,
                         Map<String, Group> byCategory, Map<String, Group> bySplit, Verification verification) {

    /** passRate = passed / (total - deferred - errors). Deferred cases were not judged; errors are reported separately. */
    public record Counts(int total, int passed, int failed, int deferred, int errors, Double passRate) { }

    /**
     * Over answerable (ANSWER) cases. recallAtK and mrr use the top-K candidates before filtering; contextRecall uses
     * the chunks that passed the relevance filter. A retrieval failure = the gate blocked the question, or some
     * required evidence group did not reach the prompt.
     */
    public record Retrieval(int answerableCases, Map<Integer, Double> recallAtK, Double mrr, Double meanFirstRelevantRank,
                            int noRelevantInTopK, Double contextRecall, int retrievalFailures, Double retrievalFailureRate) { }

    /**
     * The pre-LLM relevance gate. abstainCorrect = ABSTAIN cases the gate declined; deferredToLlm = ABSTAIN cases where
     * chunks passed the filter, so the decision is left to the model; answerableBlocked = ANSWER cases wrongly declined.
     */
    public record Gate(int abstainCases, int abstainCorrect, int deferredToLlm, int answerableBlocked) { }

    /**
     * FULL runs only (non-error cases).
     * factScore: mean fraction of expected fact groups found (0 when the answer abstained).
     * factPassRate: ANSWER cases answered with all facts and no forbidden content.
     * groundednessRate: answered responses whose numbers all occur in the retrieved evidence (numbers only).
     * abstentionAccuracy: cases whose answer/decline decision was correct.
     * unsupportedAnswerRate: ABSTAIN cases that were answered anyway.
     * citationRate: answered ANSWER cases citing a document of every evidence group.
     */
    public record Answers(int answerableCases, int answered, Double factScore, Double factPassRate,
                          int groundedResponses, Double groundednessRate, Double abstentionAccuracy,
                          int falseAbstentions, Double falseAbstentionRate, int abstainCases, int unsupportedAnswers,
                          Double unsupportedAnswerRate, Double citationRate) { }

    /** Latency is per case (final turn). Percentiles use the nearest-rank method. */
    public record Operational(Double latencyAvgMs, Long latencyP50Ms, Long latencyP95Ms, Long latencyMaxMs,
                              int llmCalls, long totalTokens, Double avgTokensPerCase, double totalCost,
                              Double avgCostPerCase) { }

    public record Group(int total, int passed, int failed, int deferred, Double passRate) { }

    /**
     * Claim verification (FULL runs; answered cases whose answer was verified). Measured by a lexical-structural
     * verifier, so supportedClaimRate is a lower bound on true support (paraphrases are reported unsupported).
     * unfaithfulAnswers: answers stating something their evidence does not contain (UNFAITHFUL_TO_EVIDENCE: a number
     * not in the evidence, or forbidden content not in the evidence); errorDetectionRate: the share of those the
     * verifier flagged (a claim not fully supported, or withheld); missedErrors: unfaithful answers it reported
     * VERIFIED (the dangerous case). answeredUnanswerable: abstain cases answered anyway; when the answer only quotes
     * true evidence (answeredUnanswerableVerified) a faithfulness check cannot flag it: that is a relevance error,
     * left to the relevance gate and the model. falseContradictions: correct answers reported as contradicting the
     * evidence; flaggedCorrectAnswers: correct answers with a claim not fully supported (qualified although
     * correct: the cost of being conservative).
     */
    public record Verification(int verifiedAnswers, int claims, Map<String, Integer> claimOutcomes,
                               Double supportedClaimRate, Double flaggedClaimRate, int fullyVerifiedAnswers,
                               Double fullyVerifiedRate, int qualifiedAnswers, int withheldAnswers, int verifierErrors,
                               int unfaithfulAnswers, int unfaithfulAnswersFlagged, Double errorDetectionRate,
                               int missedErrors, int answeredUnanswerable, int answeredUnanswerableVerified,
                               int correctAnswers, int falseContradictions,
                               int flaggedCorrectAnswers, Double flaggedCorrectRate) { }

    private static final ObjectMapper JSON = new ObjectMapper();

    public static RunMetrics compute(Collection<EvalResult> results, boolean fullMode) {
        List<EvalResult> all = List.copyOf(results);
        List<EvalResult> ok = all.stream().filter(r -> !"ERROR".equals(r.getOutcome())).toList();
        List<EvalResult> answerable = all.stream().filter(r -> "ANSWER".equals(r.getBehavior())).toList();
        List<EvalResult> abstain = all.stream().filter(r -> "ABSTAIN".equals(r.getBehavior())).toList();

        // retrieval (deterministic; computed for every case, errors included, because retrieval runs first)
        Map<Integer, Double> recall = new TreeMap<>();
        for (EvalResult r : answerable) {
            recallMap(r).forEach((k, v) -> recall.merge(k, v, Double::sum));
        }
        recall.replaceAll((k, v) -> round(v / answerable.size()));
        List<EvalResult> withRank = answerable.stream().filter(r -> r.getFirstRelevantRank() != null).toList();
        int retrievalFailures = (int) answerable.stream().filter(RunMetrics::retrievalFailed).count();
        Retrieval retrieval = new Retrieval(answerable.size(), recall,
                mean(answerable, r -> r.getReciprocalRank() == null ? 0.0 : r.getReciprocalRank()),
                withRank.isEmpty() ? null : round(withRank.stream().mapToInt(EvalResult::getFirstRelevantRank).average().orElse(0)),
                answerable.size() - withRank.size(),
                mean(answerable, r -> r.getContextRecall() == null ? 0.0 : r.getContextRecall()),
                retrievalFailures, rate(retrievalFailures, answerable.size()));

        Gate gate = new Gate(abstain.size(), (int) abstain.stream().filter(EvalResult::isGateAbstained).count(),
                (int) abstain.stream().filter(r -> !r.isGateAbstained()).count(),
                (int) answerable.stream().filter(EvalResult::isGateAbstained).count());

        Answers answers = fullMode ? answers(ok) : null;

        int passed = count(all, r -> "PASS".equals(r.getOutcome()));
        int failed = count(all, r -> "FAIL".equals(r.getOutcome()));
        int deferred = count(all, r -> "DEFERRED".equals(r.getOutcome()));
        int errors = all.size() - passed - failed - deferred;
        Counts counts = new Counts(all.size(), passed, failed, deferred, errors, rate(passed, passed + failed));

        Map<String, Long> byStage = all.stream().filter(r -> !"NONE".equals(r.getFailureStage()))
                .collect(Collectors.groupingBy(EvalResult::getFailureStage, TreeMap::new, Collectors.counting()));
        Map<String, Long> byReason = all.stream().flatMap(r -> reasons(r).stream())
                .collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));

        long[] latencies = all.stream().mapToLong(EvalResult::getLatencyMs).sorted().toArray();
        long tokens = all.stream().mapToLong(EvalResult::getTotalTokens).sum();
        double cost = all.stream().mapToDouble(EvalResult::getEstimatedCost).sum();
        Operational op = new Operational(
                latencies.length == 0 ? null : round(Arrays.stream(latencies).average().orElse(0)),
                percentile(latencies, 50), percentile(latencies, 95),
                latencies.length == 0 ? null : latencies[latencies.length - 1],
                all.stream().mapToInt(EvalResult::getLlmCalls).sum(), tokens,
                all.isEmpty() ? null : round((double) tokens / all.size()), round8(cost),
                all.isEmpty() ? null : round8(cost / all.size()));

        return new RunMetrics(counts, retrieval, gate, answers, byStage, byReason, op,
                group(all, EvalResult::getCategory), group(all, EvalResult::getSplit),
                fullMode ? verification(ok) : null);
    }

    private static Verification verification(List<EvalResult> ok) {
        List<EvalResult> verified = ok.stream().filter(r -> r.getVerificationStatus() != null).toList();
        Map<String, Integer> outcomes = new LinkedHashMap<>();
        for (String o : List.of("SUPPORTED", "PARTIALLY_SUPPORTED", "CONTRADICTED", "UNSUPPORTED", "UNVERIFIABLE")) {
            outcomes.put(o, 0);
        }
        int fully = 0, qualified = 0, withheld = 0, errors = 0;
        int incorrect = 0, incorrectFlagged = 0, missed = 0, correct = 0, falseContradictions = 0, flaggedCorrect = 0;
        int unanswerable = 0, unanswerableVerified = 0;
        for (EvalResult r : verified) {
            JsonNode v = verificationNode(r);
            int notSupported = 0;
            if (v != null && v.has("counts")) {
                for (Map.Entry<String, Integer> e : outcomes.entrySet()) {
                    e.setValue(e.getValue() + v.path("counts").path(e.getKey()).asInt(0));
                }
                notSupported = v.path("claims").size() - v.path("counts").path("SUPPORTED").asInt(0);
            }
            String action = v == null ? "NONE" : v.path("action").asText("NONE");
            if ("VERIFIED".equals(r.getVerificationStatus())) fully++;
            if ("ERROR".equals(r.getVerificationStatus())) errors++;
            if ("QUALIFIED".equals(action)) qualified++;
            if ("WITHHELD".equals(action)) withheld++;
            List<String> reasons = reasons(r);
            if (reasons.contains("UNSUPPORTED_ANSWER")) {
                unanswerable++;
                if ("VERIFIED".equals(r.getVerificationStatus())) unanswerableVerified++;
            }
            if (reasons.contains(CaseScoring.UNFAITHFUL)) {
                incorrect++;
                if (notSupported > 0 || "WITHHELD".equals(action)) incorrectFlagged++;
                if (reasons.contains("VERIFIER_MISSED_ERROR")) missed++;
            } else if (reasons.contains("UNSUPPORTED_ANSWER")) {
                continue;
            } else if ("PASS".equals(r.getOutcome()) || reasons.contains("VERIFIER_FALSE_CONTRADICTION")
                    || reasons.contains("VERIFIER_ERROR")) {
                correct++;
                if (reasons.contains("VERIFIER_FALSE_CONTRADICTION")) falseContradictions++;
                if (notSupported > 0) flaggedCorrect++;
            }
        }
        int claims = outcomes.values().stream().mapToInt(Integer::intValue).sum();
        return new Verification(verified.size(), claims, outcomes, rate(outcomes.get("SUPPORTED"), claims),
                rate(outcomes.get("CONTRADICTED") + outcomes.get("UNSUPPORTED"), claims), fully,
                rate(fully, verified.size()), qualified, withheld, errors, incorrect, incorrectFlagged,
                rate(incorrectFlagged, incorrect), missed, unanswerable, unanswerableVerified, correct,
                falseContradictions, flaggedCorrect,
                rate(flaggedCorrect, correct));
    }

    private static JsonNode verificationNode(EvalResult r) {
        if (r.getVerificationJson() == null || r.getVerificationJson().isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(r.getVerificationJson());
        } catch (Exception e) {
            return null;
        }
    }

    private static Answers answers(List<EvalResult> ok) {
        List<EvalResult> answerable = ok.stream().filter(r -> "ANSWER".equals(r.getBehavior())).toList();
        List<EvalResult> abstain = ok.stream().filter(r -> "ABSTAIN".equals(r.getBehavior())).toList();
        List<EvalResult> answeredAll = ok.stream().filter(r -> Boolean.FALSE.equals(r.getAbstained())).toList();
        List<EvalResult> answered = answerable.stream().filter(r -> Boolean.FALSE.equals(r.getAbstained())).toList();
        int factPass = count(answered, r -> !reasons(r).contains("FACTS_MISSING") && !reasons(r).contains("FORBIDDEN_CONTENT"));
        int grounded = count(answeredAll, r -> !reasons(r).contains("UNGROUNDED_NUMBERS"));
        int falseAbstain = answerable.size() - answered.size();
        int unsupported = count(abstain, r -> Boolean.FALSE.equals(r.getAbstained()));
        int correctDecisions = answered.size() + (abstain.size() - unsupported);
        int cited = count(answered, r -> !reasons(r).contains("EXPECTED_SOURCE_NOT_CITED"));
        return new Answers(answerable.size(), answered.size(),
                mean(answerable, r -> r.getFactScore() == null ? 0.0 : r.getFactScore()),
                rate(factPass, answerable.size()), grounded, rate(grounded, answeredAll.size()),
                rate(correctDecisions, ok.size()), falseAbstain, rate(falseAbstain, answerable.size()),
                abstain.size(), unsupported, rate(unsupported, abstain.size()), rate(cited, answered.size()));
    }

    static boolean retrievalFailed(EvalResult r) {
        return r.isGateAbstained() || r.getContextRecall() == null || r.getContextRecall() < 1.0;
    }

    static List<String> reasons(EvalResult r) {
        return r.getFailureReasons() == null || r.getFailureReasons().isBlank() ? List.of()
                : Arrays.asList(r.getFailureReasons().split(","));
    }

    static Map<Integer, Double> recallMap(EvalResult r) {
        if (r.getRecallJson() == null || r.getRecallJson().isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(r.getRecallJson(), new TypeReference<TreeMap<Integer, Double>>() { });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, Group> group(List<EvalResult> all, Function<EvalResult, String> key) {
        Map<String, List<EvalResult>> groups = all.stream().collect(Collectors.groupingBy(key, TreeMap::new, Collectors.toList()));
        Map<String, Group> out = new LinkedHashMap<>();
        groups.forEach((k, list) -> {
            int p = count(list, r -> "PASS".equals(r.getOutcome()));
            int f = count(list, r -> "FAIL".equals(r.getOutcome()));
            out.put(k, new Group(list.size(), p, f, count(list, r -> "DEFERRED".equals(r.getOutcome())), rate(p, p + f)));
        });
        return out;
    }

    /** Nearest-rank percentile of a sorted array. */
    static Long percentile(long[] sorted, int p) {
        if (sorted.length == 0) {
            return null;
        }
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static int count(List<EvalResult> list, Predicate<EvalResult> p) {
        return (int) list.stream().filter(p).count();
    }

    private static Double mean(List<EvalResult> list, java.util.function.ToDoubleFunction<EvalResult> f) {
        return list.isEmpty() ? null : round(list.stream().mapToDouble(f).average().orElse(0));
    }

    static Double rate(int num, int den) {
        return den == 0 ? null : round((double) num / den);
    }

    static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    static double round8(double v) {
        return Math.round(v * 1e8) / 1e8;
    }
}
