package com.company.chatbot.evaluation;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.chat.ChatService;
import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.evaluation.EvalDataset.EvalCase;
import com.company.chatbot.evaluation.EvalDataset.Split;
import com.company.chatbot.rag.PipelineSettings;
import com.company.chatbot.rag.QueryProcessor;
import com.company.chatbot.rag.RetrievalResult;
import com.company.chatbot.rag.ScoredChunk;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression gate for the Phase 2 evidence-selection investigation (MD-06 and the compound-question misses).
 *
 * <p>Measured with dataset v1.1.0 (cap 5 chunks, threshold 0.40), whole-question retrieval vs decomposition:
 * calibration full context recall 17/19 vs 19/19 (MD-07, MD-08 fixed), context tokens 855 vs 822; held-out 24/25 vs
 * 25/25 (MD-06 fixed), 1054 vs 1028 tokens; the relevance gate declines the same 14 abstain cases either way.
 * Raising the cap to 6, or reserving a slot for a second document, did not fix MD-07/MD-08 (their second topic scores
 * 0.27-0.30, below the threshold), so neither was adopted.
 */
class RetrievalSelectionRegressionTest extends AbstractIntegrationTest {

    @Autowired ChatService chat;
    @Autowired EvalDatasetLoader loader;
    @Autowired AiProperties ai;
    @Autowired QueryProcessor queries;

    record Measure(int answerable, int fullRecall, List<String> misses, long contextTokens, int gateDeclined,
                   Set<String> declined) { }

    @Test
    void decompositionFixesCompoundQuestionsWithoutMoreTokensOrAWeakerGate() {
        boolean original = ai.getRetrieval().isDecomposeCompoundQuestions();
        try {
            for (Split split : Split.values()) {
                ai.getRetrieval().setDecomposeCompoundQuestions(false);
                Measure whole = measure(split);
                ai.getRetrieval().setDecomposeCompoundQuestions(true);
                Measure decomposed = measure(split);
                System.out.println("SELECTION " + split + " whole=" + whole + " decomposed=" + decomposed);

                assertThat(decomposed.fullRecall()).as(split + " full context recall").isEqualTo(decomposed.answerable());
                assertThat(decomposed.contextTokens()).as(split + " context tokens").isLessThanOrEqualTo(whole.contextTokens());
                assertThat(decomposed.declined()).as(split + " gate decisions").isEqualTo(whole.declined());
            }
        } finally {
            ai.getRetrieval().setDecomposeCompoundQuestions(original);
        }
    }

    @Test
    void theCasesThatMotivatedTheChangeAreFixed() {
        PipelineSettings s = PipelineSettings.of(PipelineMode.OPTIMIZED, ai);
        Map<String, EvalCase> byId = new LinkedHashMap<>();
        loader.dataset().cases().forEach(c -> byId.put(c.id(), c));
        for (String id : List.of("MD-06", "MD-07", "MD-08")) {
            EvalCase c = byId.get(id);
            RetrievalResult rr = chat.retrieve(c.question(), null, s);
            assertThat(contextRecall(c, rr.selected())).as(id).isEqualTo(1.0);
            assertThat(rr.selected()).as(id + " chunk cap").hasSizeLessThanOrEqualTo(s.maxContextChunks());
            // the merged counters add up, as for a single retrieval
            assertThat(rr.belowThreshold() + rr.duplicatesRemoved() + rr.droppedOverCap() + rr.selected().size())
                    .as(id + " counters").isEqualTo(rr.candidates().size());
        }
    }

    /**
     * Threshold investigation (0.40 vs 0.50), measured with decomposition on: on calibration the weakest required
     * evidence of MD-08 (0.454) and MD-04 (0.456) lies between the two thresholds, so 0.50 would make answerable
     * questions lose evidence, while it would newly decline only II-07 (0.482; II-09 0.427 on held-out). 0.40 is kept;
     * this pins that every calibration answerable case's evidence is eligible at 0.40 and some of it is not at 0.50.
     */
    @Test
    void currentThresholdKeepsAllCalibrationEvidenceEligible() {
        PipelineSettings s = PipelineSettings.of(PipelineMode.OPTIMIZED, ai);
        assertThat(s.minSimilarity()).isEqualTo(0.40);
        double minWeakest = 1;
        for (Split split : Split.values()) {
            List<String> ans = new ArrayList<>();
            List<String> abs = new ArrayList<>();
            for (EvalCase c : loader.dataset().cases(split)) {
                List<String> prior = c.priorTurns();
                RetrievalResult rr = chat.retrieve(c.question(), prior.isEmpty() ? null : prior.get(prior.size() - 1), s);
                if (c.expectsAnswer()) {
                    double weakest = c.evidence().stream().mapToDouble(group -> rr.candidates().stream()
                            .filter(x -> group.stream().anyMatch(r -> r.key().equals(x.chunk().sourceFile() + "#" + x.chunk().section())))
                            .mapToDouble(ScoredChunk::score).max().orElse(0)).min().orElse(0);
                    ans.add(String.format("%.3f %s", weakest, c.id()));
                    if (split == Split.CALIBRATION) minWeakest = Math.min(minWeakest, weakest);
                } else {
                    double best = rr.candidates().stream().mapToDouble(ScoredChunk::score).max().orElse(0);
                    abs.add(String.format("%.3f %s", best, c.id()));
                }
            }
            ans.sort(null);
            abs.sort(null);
            System.out.println("MARGIN " + split + " answerable-weakest=" + ans.subList(0, Math.min(6, ans.size()))
                    + " abstain-best(top)=" + abs.subList(Math.max(0, abs.size() - 4), abs.size()));
        }
        assertThat(minWeakest).isBetween(0.40, 0.50);
    }

    @Test
    void subQuestionSplitting() {
        assertThat(queries.subQuestions("What is the hotel limit, and can I claim a certification?"))
                .containsExactly("What is the hotel limit", "can I claim a certification?");
        assertThat(queries.subQuestions("How many leave days do I get? What about sick leave?"))
                .containsExactly("How many leave days do I get", "What about sick leave?");
        // not compound: "and" inside a noun phrase, or a part too short to retrieve on its own
        assertThat(queries.subQuestions("Are hotels and meals reimbursed?")).containsExactly("Are hotels and meals reimbursed?");
        assertThat(queries.subQuestions("Leave? Ok?")).containsExactly("Leave? Ok?");
        assertThat(queries.subQuestions("")).isEmpty();
    }

    private Measure measure(Split split) {
        PipelineSettings s = PipelineSettings.of(PipelineMode.OPTIMIZED, ai);
        int n = 0, full = 0;
        long tokens = 0;
        List<String> misses = new ArrayList<>();
        Set<String> declined = new HashSet<>();
        int abstain = 0;
        for (EvalCase c : loader.dataset().cases(split)) {
            List<String> prior = c.priorTurns();
            RetrievalResult rr = chat.retrieve(c.question(), prior.isEmpty() ? null : prior.get(prior.size() - 1), s);
            tokens += rr.selected().stream().mapToLong(x -> x.chunk().tokenCount()).sum();
            if (c.expectsAnswer()) {
                n++;
                if (contextRecall(c, rr.selected()) == 1.0) full++; else misses.add(c.id());
            } else {
                abstain++;
                if (rr.selected().isEmpty()) declined.add(c.id());
            }
        }
        return new Measure(n, full, misses, tokens, abstain == 0 ? 0 : declined.size(), declined);
    }

    static double contextRecall(EvalCase c, List<ScoredChunk> selected) {
        Set<String> keys = new HashSet<>();
        selected.forEach(x -> keys.add(x.chunk().sourceFile() + "#" + x.chunk().section()));
        long ok = c.evidence().stream().filter(g -> g.stream().anyMatch(r -> keys.contains(r.key()))).count();
        return (double) ok / c.evidence().size();
    }
}
