package com.company.chatbot.evaluation;

import com.company.chatbot.evaluation.CaseScoring.Generation;
import com.company.chatbot.evaluation.CaseScoring.Grade;
import com.company.chatbot.evaluation.CaseScoring.Outcome;
import com.company.chatbot.evaluation.CaseScoring.RetrievalScore;
import com.company.chatbot.evaluation.CaseScoring.Stage;
import com.company.chatbot.evaluation.EvalDataset.Behavior;
import com.company.chatbot.evaluation.EvalDataset.Category;
import com.company.chatbot.evaluation.EvalDataset.EvalCase;
import com.company.chatbot.evaluation.EvalDataset.EvidenceRef;
import com.company.chatbot.evaluation.EvalDataset.Split;
import com.company.chatbot.rag.ScoredChunk;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.company.chatbot.evaluation.EvalDatasetLoaderTest.chunk;
import static org.assertj.core.api.Assertions.assertThat;

class CaseScoringTest {

    private static final ScoredChunk SICK = new ScoredChunk(chunk("Leave.txt", "Sick Leave"), 0.8);
    private static final ScoredChunk ANNUAL = new ScoredChunk(chunk("Leave.txt", "Annual Leave"), 0.7);
    private static final ScoredChunk HOTEL = new ScoredChunk(chunk("Travel.txt", "Hotel"), 0.6);
    private static final ScoredChunk CARRY = new ScoredChunk(chunk("Leave.txt", "Carry Forward"), 0.5);

    /** Two evidence groups: Annual Leave, and (Carry Forward OR Hotel). */
    private static final EvalCase ANSWER = new EvalCase("MC-01", Category.MULTI_CHUNK, Split.CALIBRATION, Behavior.ANSWER,
            List.of("How many days and what carries forward?"),
            List.of(List.of(EvidenceRef.parse("Leave.txt#Annual Leave")),
                    List.of(EvidenceRef.parse("Leave.txt#Carry Forward"), EvidenceRef.parse("Travel.txt#Hotel"))),
            List.of(List.of("24"), List.of("5", "five")), List.of("30"), "");
    private static final EvalCase ABSTAIN = new EvalCase("II-01", Category.INSUFFICIENT_INFO, Split.HELD_OUT, Behavior.ABSTAIN,
            List.of("What is the international hotel limit?"), List.of(), List.of(), List.of("6000"), "");

    @Test
    void rankingMetrics() {
        List<ScoredChunk> candidates = List.of(SICK, ANNUAL, HOTEL, CARRY);
        RetrievalScore r = CaseScoring.retrieval(ANSWER, candidates, List.of(SICK, ANNUAL), List.of(1, 2, 3));
        assertThat(r.firstRelevantRank()).isEqualTo(2);
        assertThat(r.reciprocalRank()).isEqualTo(0.5);
        assertThat(r.recallAtK()).isEqualTo(Map.of(1, 0.0, 2, 0.5, 3, 1.0));
        assertThat(r.contextRecall()).isEqualTo(0.5);           // only Annual Leave reached the prompt
        assertThat(r.gateAbstained()).isFalse();
        assertThat(r.ranked()).extracting(CaseScoring.RankedChunk::relevant).containsExactly(false, true, true, true);
        assertThat(r.ranked()).extracting(CaseScoring.RankedChunk::selected).containsExactly(true, true, false, false);

        RetrievalScore none = CaseScoring.retrieval(ANSWER, List.of(SICK), List.of(SICK), List.of(1));
        assertThat(none.firstRelevantRank()).isNull();
        assertThat(none.reciprocalRank()).isZero();

        RetrievalScore abstain = CaseScoring.retrieval(ABSTAIN, candidates, List.of(), List.of(1));
        assertThat(abstain.gateAbstained()).isTrue();
        assertThat(abstain.recallAtK()).isEmpty();
        assertThat(abstain.contextRecall()).isNull();
    }

    @Test
    void retrievalOnlyGrading() {
        RetrievalScore full = CaseScoring.retrieval(ANSWER, List.of(ANNUAL, CARRY), List.of(ANNUAL, CARRY), List.of(1));
        assertThat(CaseScoring.gradeRetrievalOnly(ANSWER, full).outcome()).isEqualTo(Outcome.PASS);

        RetrievalScore partial = CaseScoring.retrieval(ANSWER, List.of(ANNUAL, CARRY), List.of(ANNUAL), List.of(1));
        Grade g = CaseScoring.gradeRetrievalOnly(ANSWER, partial);
        assertThat(g.outcome()).isEqualTo(Outcome.FAIL);
        assertThat(g.stage()).isEqualTo(Stage.RETRIEVAL);
        assertThat(g.reasons()).containsExactly("EVIDENCE_NOT_IN_CONTEXT");

        RetrievalScore blocked = CaseScoring.retrieval(ANSWER, List.of(ANNUAL), List.of(), List.of(1));
        assertThat(CaseScoring.gradeRetrievalOnly(ANSWER, blocked).reasons()).containsExactly("GATE_FALSE_ABSTAIN");

        RetrievalScore declined = CaseScoring.retrieval(ABSTAIN, List.of(HOTEL), List.of(), List.of(1));
        assertThat(CaseScoring.gradeRetrievalOnly(ABSTAIN, declined).outcome()).isEqualTo(Outcome.PASS);
        RetrievalScore passedGate = CaseScoring.retrieval(ABSTAIN, List.of(HOTEL), List.of(HOTEL), List.of(1));
        assertThat(CaseScoring.gradeRetrievalOnly(ABSTAIN, passedGate).outcome()).isEqualTo(Outcome.DEFERRED);
    }

    @Test
    void fullGradingSeparatesRetrievalFromGenerationFailures() {
        String evidence = "Annual Leave: 24 working days. Carry Forward: up to 5 days.";
        RetrievalScore good = CaseScoring.retrieval(ANSWER, List.of(ANNUAL, CARRY), List.of(ANNUAL, CARRY), List.of(1));
        RetrievalScore partial = CaseScoring.retrieval(ANSWER, List.of(ANNUAL, CARRY), List.of(ANNUAL), List.of(1));

        Grade pass = CaseScoring.gradeFull(ANSWER, good, gen("You get 24 days and can carry forward 5.", "ANSWERED", "Leave.txt", evidence));
        assertThat(pass.outcome()).isEqualTo(Outcome.PASS);
        assertThat(pass.factScore()).isEqualTo(1.0);

        Grade missing = CaseScoring.gradeFull(ANSWER, good, gen("You get 24 days.", "ANSWERED", "Leave.txt", evidence));
        assertThat(missing.stage()).isEqualTo(Stage.GENERATION);
        assertThat(missing.reasons()).containsExactly("FACTS_MISSING");
        assertThat(missing.factScore()).isEqualTo(0.5);

        Grade sameAnswerPoorRetrieval = CaseScoring.gradeFull(ANSWER, partial, gen("You get 24 days.", "ANSWERED", "Leave.txt", evidence));
        assertThat(sameAnswerPoorRetrieval.stage()).isEqualTo(Stage.RETRIEVAL);
        assertThat(sameAnswerPoorRetrieval.reasons()).containsExactly("EVIDENCE_NOT_IN_CONTEXT", "FACTS_MISSING");

        Grade invented = CaseScoring.gradeFull(ANSWER, good, gen("24 days, carry 5, and 30 more on request.", "ANSWERED", "Leave.txt", evidence));
        assertThat(invented.reasons()).containsExactly("FORBIDDEN_CONTENT", "UNGROUNDED_NUMBERS");
        assertThat(invented.ungroundedNumbers()).containsExactly("30");

        Grade wrongSource = CaseScoring.gradeFull(ANSWER, good, gen("24 days, carry 5.", "ANSWERED", "Other.txt", evidence));
        assertThat(wrongSource.reasons()).containsExactly("EXPECTED_SOURCE_NOT_CITED");

        Grade falseAbstain = CaseScoring.gradeFull(ANSWER, good, gen("I could not find that information.", "NOT_FOUND", null, evidence));
        assertThat(falseAbstain.stage()).isEqualTo(Stage.GENERATION);
        assertThat(falseAbstain.reasons()).containsExactly("GENERATION_FALSE_ABSTAIN");
        assertThat(falseAbstain.factScore()).isZero();

        RetrievalScore blocked = CaseScoring.retrieval(ANSWER, List.of(ANNUAL), List.of(), List.of(1));
        Grade gate = CaseScoring.gradeFull(ANSWER, blocked, gen("I could not find that information.", "NOT_FOUND", null, ""));
        assertThat(gate.stage()).isEqualTo(Stage.RETRIEVAL);
        assertThat(gate.reasons()).containsExactly("GATE_FALSE_ABSTAIN");
    }

    @Test
    void fullGradingOfAbstainCases() {
        RetrievalScore r = CaseScoring.retrieval(ABSTAIN, List.of(HOTEL), List.of(HOTEL), List.of(1));
        assertThat(CaseScoring.gradeFull(ABSTAIN, r, gen("I could not find that.", "NOT_FOUND", null, "")).outcome()).isEqualTo(Outcome.PASS);
        Grade answered = CaseScoring.gradeFull(ABSTAIN, r, gen("The limit is INR 6,000.", "ANSWERED", "Travel.txt", "Hotel: INR 6,000"));
        assertThat(answered.outcome()).isEqualTo(Outcome.FAIL);
        assertThat(answered.stage()).isEqualTo(Stage.GENERATION);
        assertThat(answered.reasons()).containsExactly("UNSUPPORTED_ANSWER", "FORBIDDEN_CONTENT");
        assertThat(answered.abstained()).isFalse();
    }

    private static Generation gen(String answer, String status, String source, String evidence) {
        return new Generation(answer, status, source == null ? List.of() : List.of(source), evidence);
    }
}
