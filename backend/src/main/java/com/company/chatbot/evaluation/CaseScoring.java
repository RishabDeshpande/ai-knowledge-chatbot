package com.company.chatbot.evaluation;

import com.company.chatbot.evaluation.EvalDataset.EvalCase;
import com.company.chatbot.evaluation.EvalDataset.EvidenceRef;
import com.company.chatbot.rag.ScoredChunk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Pure scoring of one evaluation case: retrieval ranking metrics, then the pass/fail decision with its failure stage. */
public final class CaseScoring {

    public enum Outcome { PASS, FAIL, DEFERRED, ERROR }

    /**
     * Where a failure originates. RETRIEVAL: the evidence never reached the prompt. GENERATION: it did, the answer
     * failed. VERIFICATION: the answer was correct, but the claim verifier contradicted it or failed.
     */
    public enum Stage { NONE, RETRIEVAL, GENERATION, VERIFICATION, ERROR }

    public record RankedChunk(int rank, String source, String section, double score, boolean selected, boolean relevant) { }

    /**
     * @param firstRelevantRank 1-based rank of the first expected chunk among the top-K candidates, null if absent
     * @param recallAtK         fraction of evidence groups satisfied within the first K candidates
     * @param contextRecall     fraction of evidence groups satisfied by the chunks that passed the relevance filter
     *                          (what the prompt receives)
     * @param gateAbstained     no chunk passed the relevance filter, so the pipeline answers "not found" without the LLM
     */
    public record RetrievalScore(List<RankedChunk> ranked, Integer firstRelevantRank, Double reciprocalRank,
                                 Map<Integer, Double> recallAtK, Double contextRecall, boolean gateAbstained) { }

    /** The generated answer of a FULL run. */
    public record Generation(String answer, String status, List<String> sources, String evidenceText) {
        public boolean abstained() {
            return "NOT_FOUND".equals(status);
        }
    }

    public record Grade(Outcome outcome, Stage stage, List<String> reasons, Boolean abstained, Double factScore,
                        List<String> missingFacts, List<String> forbiddenHits, List<String> ungroundedNumbers,
                        Boolean sourcesCited) { }

    private CaseScoring() { }

    public static RetrievalScore retrieval(EvalCase c, List<ScoredChunk> candidates, List<ScoredChunk> selected, List<Integer> ks) {
        Set<String> relevant = c.evidence().stream().flatMap(List::stream).map(EvidenceRef::key).collect(Collectors.toSet());
        Set<String> selectedIds = selected.stream().map(s -> s.chunk().id()).collect(Collectors.toSet());
        List<RankedChunk> ranked = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            ScoredChunk s = candidates.get(i);
            String key = s.chunk().sourceFile() + "#" + s.chunk().section();
            ranked.add(new RankedChunk(i + 1, s.chunk().sourceFile(), s.chunk().section(), round(s.score(), 4),
                    selectedIds.contains(s.chunk().id()), relevant.contains(key)));
        }
        boolean gate = selected.isEmpty();
        if (!c.expectsAnswer()) {
            return new RetrievalScore(ranked, null, null, Map.of(), null, gate);
        }
        Integer first = ranked.stream().filter(RankedChunk::relevant).map(RankedChunk::rank).findFirst().orElse(null);
        Map<Integer, Double> recall = new LinkedHashMap<>();
        for (int k : ks) {
            recall.put(k, groupsSatisfied(c, ranked.stream().filter(r -> r.rank() <= k).toList()));
        }
        double context = groupsSatisfied(c, ranked.stream().filter(RankedChunk::selected).toList());
        return new RetrievalScore(ranked, first, first == null ? 0.0 : 1.0 / first, recall, context, gate);
    }

    private static double groupsSatisfied(EvalCase c, List<RankedChunk> chunks) {
        Set<String> keys = chunks.stream().map(r -> r.source() + "#" + r.section()).collect(Collectors.toSet());
        long ok = c.evidence().stream().filter(g -> g.stream().anyMatch(ref -> keys.contains(ref.key()))).count();
        return c.evidence().isEmpty() ? 1.0 : round((double) ok / c.evidence().size(), 4);
    }

    /** RETRIEVAL mode: only what the retriever and the pre-LLM gate decide can be judged. */
    public static Grade gradeRetrievalOnly(EvalCase c, RetrievalScore r) {
        if (c.expectsAnswer()) {
            if (r.gateAbstained()) {
                return grade(Outcome.FAIL, Stage.RETRIEVAL, List.of("GATE_FALSE_ABSTAIN"));
            }
            if (r.contextRecall() < 1.0) {
                return grade(Outcome.FAIL, Stage.RETRIEVAL, List.of("EVIDENCE_NOT_IN_CONTEXT"));
            }
            return grade(Outcome.PASS, Stage.NONE, List.of());
        }
        if (r.gateAbstained()) {
            return grade(Outcome.PASS, Stage.NONE, List.of());
        }
        // Chunks passed the filter: whether the system declines is now decided by the LLM, which this mode does not run.
        return grade(Outcome.DEFERRED, Stage.NONE, List.of("GATE_PASSED_DECISION_DEFERRED_TO_LLM"));
    }

    /** FULL mode: the generated answer is judged; a failure is attributed to retrieval when the evidence was missing. */
    public static Grade gradeFull(EvalCase c, RetrievalScore r, Generation g) {
        List<String> reasons = new ArrayList<>();
        List<String> forbidden = AnswerChecks.forbiddenHits(g.answer(), c.forbidden());
        if (!c.expectsAnswer()) {
            if (g.abstained()) {
                return new Grade(Outcome.PASS, Stage.NONE, List.of(), true, null, List.of(), List.of(), List.of(), null);
            }
            reasons.add("UNSUPPORTED_ANSWER");
            if (!forbidden.isEmpty()) reasons.add("FORBIDDEN_CONTENT");
            List<String> ungrounded = AnswerChecks.ungroundedNumbers(g.answer(), g.evidenceText(), c.question());
            return new Grade(Outcome.FAIL, Stage.GENERATION, reasons, false, null, List.of(), forbidden, ungrounded, null);
        }
        boolean evidenceMissing = r.gateAbstained() || r.contextRecall() < 1.0;
        if (g.abstained()) {
            if (r.gateAbstained()) {
                reasons.add("GATE_FALSE_ABSTAIN");
            } else {
                reasons.add(evidenceMissing ? "EVIDENCE_NOT_IN_CONTEXT" : "GENERATION_FALSE_ABSTAIN");
            }
            return new Grade(Outcome.FAIL, evidenceMissing ? Stage.RETRIEVAL : Stage.GENERATION, reasons, true, 0.0,
                    c.facts().stream().map(f -> String.join(" | ", f)).toList(), forbidden, List.of(), false);
        }
        AnswerChecks.FactResult facts = AnswerChecks.facts(g.answer(), c.facts());
        List<String> ungrounded = AnswerChecks.ungroundedNumbers(g.answer(), g.evidenceText(), c.question());
        boolean cited = c.evidence().stream().allMatch(group -> group.stream().anyMatch(ref -> g.sources().contains(ref.source())));
        if (!facts.allMatched()) reasons.add("FACTS_MISSING");
        if (!forbidden.isEmpty()) reasons.add("FORBIDDEN_CONTENT");
        if (!ungrounded.isEmpty()) reasons.add("UNGROUNDED_NUMBERS");
        if (!cited) reasons.add("EXPECTED_SOURCE_NOT_CITED");
        if (reasons.isEmpty()) {
            return new Grade(Outcome.PASS, Stage.NONE, List.of(), false, facts.score(), List.of(), List.of(), List.of(), true);
        }
        if (evidenceMissing) reasons.add(0, "EVIDENCE_NOT_IN_CONTEXT");
        return new Grade(Outcome.FAIL, evidenceMissing ? Stage.RETRIEVAL : Stage.GENERATION, reasons, false, facts.score(),
                facts.missing(), forbidden, ungrounded, cited);
    }

    /**
     * Marks an answer that states something the retrieved evidence does not contain: a number absent from the
     * evidence, or forbidden content that is not in the evidence. This is what claim verification can detect.
     * Answering an unanswerable question by quoting true but irrelevant evidence is a relevance error instead
     * (UNSUPPORTED_ANSWER alone): every quoted claim is supported, so a faithfulness check cannot flag it.
     */
    static final String UNFAITHFUL = "UNFAITHFUL_TO_EVIDENCE";

    /**
     * Folds the claim verifier's verdict into a generation grade (which was computed on the answer before the
     * verification policy changed it):
     * <ul>
     *   <li>a correct answer with a CONTRADICTED claim fails at the VERIFICATION stage (VERIFIER_FALSE_CONTRADICTION),
     *       because the user would be shown a wrong warning, or no answer;</li>
     *   <li>a verifier failure on a correct answer fails at VERIFICATION (VERIFIER_ERROR);</li>
     *   <li>an answer unfaithful to its evidence (see {@link #UNFAITHFUL}) is marked UNFAITHFUL_TO_EVIDENCE; when the
     *       verifier nevertheless reported it VERIFIED it also gets VERIFIER_MISSED_ERROR; its stage stays GENERATION.</li>
     * </ul>
     * Unsupported (as opposed to contradicted) claims in a correct answer are not failures: the verifier is lexical and
     * expected to miss paraphrases; they are counted in the run's verification metrics instead.
     */
    public static Grade withVerification(Grade g, String verificationStatus, int contradicted, String evidenceText) {
        if (verificationStatus == null || Boolean.TRUE.equals(g.abstained())) {
            return g;
        }
        List<String> reasons = new ArrayList<>(g.reasons());
        if (g.outcome() == Outcome.PASS) {
            if ("ERROR".equals(verificationStatus)) {
                reasons.add("VERIFIER_ERROR");
            } else if (contradicted > 0) {
                reasons.add("VERIFIER_FALSE_CONTRADICTION");
            } else {
                return g;
            }
            return new Grade(Outcome.FAIL, Stage.VERIFICATION, reasons, g.abstained(), g.factScore(), g.missingFacts(),
                    g.forbiddenHits(), g.ungroundedNumbers(), g.sourcesCited());
        }
        String evidence = AnswerChecks.normalize(evidenceText == null ? "" : evidenceText);
        boolean unfaithful = !g.ungroundedNumbers().isEmpty()
                || g.forbiddenHits().stream().anyMatch(h -> !evidence.contains(AnswerChecks.normalize(h)));
        if (g.outcome() == Outcome.FAIL && unfaithful) {
            reasons.add(UNFAITHFUL);
            if ("VERIFIED".equals(verificationStatus)) {
                reasons.add("VERIFIER_MISSED_ERROR");
            }
            return new Grade(g.outcome(), g.stage(), reasons, g.abstained(), g.factScore(), g.missingFacts(),
                    g.forbiddenHits(), g.ungroundedNumbers(), g.sourcesCited());
        }
        return g;
    }

    private static Grade grade(Outcome o, Stage s, List<String> reasons) {
        return new Grade(o, s, reasons, null, null, List.of(), List.of(), List.of(), null);
    }

    static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }
}
