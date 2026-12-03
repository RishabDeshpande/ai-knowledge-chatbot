package com.company.chatbot.evaluation;

import com.company.chatbot.evaluation.CaseScoring.Grade;
import com.company.chatbot.evaluation.CaseScoring.Outcome;
import com.company.chatbot.evaluation.CaseScoring.Stage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 1 integration of claim verification: the VERIFICATION failure stage and the run-level claim metrics. */
class VerificationScoringTest {

    static Grade pass() {
        return new Grade(Outcome.PASS, Stage.NONE, List.of(), false, 1.0, List.of(), List.of(), List.of(), true);
    }

    static Grade fail(List<String> reasons, List<String> forbidden, List<String> ungrounded) {
        return new Grade(Outcome.FAIL, Stage.GENERATION, reasons, false, 0.5, List.of(), forbidden, ungrounded, true);
    }

    @Test
    void falseContradictionOfACorrectAnswerIsAVerificationFailure() {
        Grade g = CaseScoring.withVerification(pass(), "CONTRADICTED", 1, "evidence");
        assertThat(g.outcome()).isEqualTo(Outcome.FAIL);
        assertThat(g.stage()).isEqualTo(Stage.VERIFICATION);
        assertThat(g.reasons()).containsExactly("VERIFIER_FALSE_CONTRADICTION");

        Grade error = CaseScoring.withVerification(pass(), "ERROR", 0, "evidence");
        assertThat(error.stage()).isEqualTo(Stage.VERIFICATION);
        assertThat(error.reasons()).containsExactly("VERIFIER_ERROR");

        // unsupported (not contradicted) claims in a correct answer are not a failure: the verifier is conservative
        assertThat(CaseScoring.withVerification(pass(), "PARTIALLY_VERIFIED", 0, "evidence")).isEqualTo(pass());
        // nothing to do without verification, or for an abstention
        assertThat(CaseScoring.withVerification(pass(), null, 0, "evidence")).isEqualTo(pass());
    }

    @Test
    void unfaithfulAnswerReportedVerifiedIsAMissedError() {
        Grade ungrounded = fail(List.of("UNGROUNDED_NUMBERS"), List.of(), List.of("30"));
        Grade g = CaseScoring.withVerification(ungrounded, "VERIFIED", 0, "24 working days of annual leave");
        assertThat(g.stage()).isEqualTo(Stage.GENERATION);   // the error is the model's; the miss is recorded
        assertThat(g.reasons()).containsExactly("UNGROUNDED_NUMBERS", CaseScoring.UNFAITHFUL, "VERIFIER_MISSED_ERROR");

        Grade caught = CaseScoring.withVerification(ungrounded, "CONTRADICTED", 1, "24 working days of annual leave");
        assertThat(caught.reasons()).containsExactly("UNGROUNDED_NUMBERS", CaseScoring.UNFAITHFUL);
    }

    @Test
    void trueButIrrelevantEvidenceIsARelevanceErrorNotAVerifierMiss() {
        // "Is international travel covered?" answered with the (true) domestic limit, quoted from the evidence
        Grade offTopic = fail(List.of("UNSUPPORTED_ANSWER", "FORBIDDEN_CONTENT"), List.of("6,000"), List.of());
        Grade g = CaseScoring.withVerification(offTopic, "VERIFIED", 0, "Up to INR 6,000 per night for domestic travel");
        assertThat(g.reasons()).containsExactly("UNSUPPORTED_ANSWER", "FORBIDDEN_CONTENT");

        // forbidden content that is not in the evidence is unfaithful
        Grade invented = fail(List.of("FORBIDDEN_CONTENT"), List.of("dental"), List.of());
        assertThat(CaseScoring.withVerification(invented, "VERIFIED", 0, "health insurance program").reasons())
                .contains(CaseScoring.UNFAITHFUL, "VERIFIER_MISSED_ERROR");
    }

    @Test
    void runMetricsAggregateClaimOutcomesAndVerifierErrors() {
        List<EvalResult> rs = List.of(
                verified("SF-01", "PASS", null, "VERIFIED", "NONE", 2, 0, 0, 0),
                verified("SF-02", "PASS", null, "PARTIALLY_VERIFIED", "QUALIFIED", 1, 1, 0, 0),
                verified("SF-03", "FAIL", "UNGROUNDED_NUMBERS," + CaseScoring.UNFAITHFUL, "CONTRADICTED", "WITHHELD", 0, 0, 1, 0),
                verified("SF-04", "FAIL", "UNGROUNDED_NUMBERS," + CaseScoring.UNFAITHFUL + ",VERIFIER_MISSED_ERROR", "VERIFIED", "NONE", 1, 0, 0, 0),
                verified("SF-05", "FAIL", "VERIFIER_FALSE_CONTRADICTION", "CONTRADICTED", "QUALIFIED", 1, 0, 1, 0),
                verified("II-01", "FAIL", "UNSUPPORTED_ANSWER", "VERIFIED", "NONE", 1, 0, 0, 0));
        RunMetrics.Verification v = RunMetrics.compute(rs, true).verification();
        assertThat(v.verifiedAnswers()).isEqualTo(6);
        assertThat(v.claims()).isEqualTo(9);
        assertThat(v.claimOutcomes()).containsEntry("SUPPORTED", 6).containsEntry("UNSUPPORTED", 1).containsEntry("CONTRADICTED", 2);
        assertThat(v.supportedClaimRate()).isCloseTo(6.0 / 9, org.assertj.core.api.Assertions.within(0.001));
        assertThat(v.fullyVerifiedAnswers()).isEqualTo(3);
        assertThat(v.qualifiedAnswers()).isEqualTo(2);
        assertThat(v.withheldAnswers()).isEqualTo(1);
        assertThat(v.unfaithfulAnswers()).isEqualTo(2);
        assertThat(v.unfaithfulAnswersFlagged()).isEqualTo(1);
        assertThat(v.errorDetectionRate()).isEqualTo(0.5);
        assertThat(v.missedErrors()).isEqualTo(1);
        assertThat(v.answeredUnanswerable()).isEqualTo(1);
        assertThat(v.answeredUnanswerableVerified()).isEqualTo(1);
        assertThat(v.correctAnswers()).isEqualTo(3);
        assertThat(v.falseContradictions()).isEqualTo(1);
        assertThat(v.flaggedCorrectAnswers()).isEqualTo(2);

        RunMetrics m = RunMetrics.compute(rs, true);
        assertThat(m.failuresByStage()).containsEntry("VERIFICATION", 1L);
        assertThat(RunMetrics.compute(rs, false).verification()).isNull();   // RETRIEVAL runs have no answers
    }

    private static EvalResult verified(String id, String outcome, String reasons, String status, String action,
                                       int supported, int unsupported, int contradicted, int partial) {
        String stage = "PASS".equals(outcome) ? "NONE"
                : reasons.contains("VERIFIER_FALSE_CONTRADICTION") ? "VERIFICATION" : "GENERATION";
        EvalResult r = RunMetricsAndComparisonTest.result(id, id.startsWith("II") ? "ABSTAIN" : "ANSWER", outcome, stage, reasons);
        r.setAbstained(false);
        r.setVerificationStatus(status);
        int total = supported + unsupported + contradicted + partial;
        StringBuilder claims = new StringBuilder("[");
        for (int i = 0; i < total; i++) claims.append(i == 0 ? "" : ",").append("{}");
        r.setVerificationJson("{\"status\":\"" + status + "\",\"action\":\"" + action + "\",\"counts\":{\"SUPPORTED\":" + supported
                + ",\"PARTIALLY_SUPPORTED\":" + partial + ",\"CONTRADICTED\":" + contradicted + ",\"UNSUPPORTED\":" + unsupported
                + ",\"UNVERIFIABLE\":0},\"claims\":" + claims + "]}");
        return r;
    }
}
