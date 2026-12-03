package com.company.chatbot.evaluation;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.conversation.ConversationService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * End-to-end evaluation through the HTTP API on the real pipeline (real embeddings and index, local extractive
 * provider, in-memory H2). No paid provider is reachable from the test profile.
 */
class EvaluationApiTest extends AbstractIntegrationTest {

    @Autowired
    EvaluationService service;
    @Autowired
    EvalRunRepository runRepository;
    @Autowired
    EvalResultRepository resultRepository;
    @Autowired
    ConversationService conversations;

    JsonNode startAndWait(String body) throws Exception {
        MockHttpServletResponse r = mvc.perform(post("/api/evaluations/runs").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse();
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        JsonNode started = json.readTree(r.getContentAsString());
        assertThat(started.path("status").asText()).isEqualTo("RUNNING");
        return waitFor(started.path("id").asText());
    }

    JsonNode waitFor(String id) throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        while (true) {
            JsonNode d = json.readTree(mvc.perform(get("/api/evaluations/runs/" + id)).andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(d.path("run").path("status").asText())) {
                return d;
            }
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("run " + id + " did not finish");
            }
            Thread.sleep(100);
        }
    }

    /**
     * Build gate: the offline retrieval evaluation of the full dataset must stay above these floors. They sit a
     * little below the values measured when Phase 1 was written (recall@5 0.987, MRR 0.954, context recall 0.987,
     * 0 answerable cases blocked, 14 of 22 abstain cases declined by the gate) so a real regression fails the build.
     */
    @Test
    void retrievalEvaluationMeetsFloorsAndIsRepeatable() throws Exception {
        JsonNode first = startAndWait("{\"mode\":\"RETRIEVAL\",\"label\":\"gate run 1\"}");
        JsonNode run = first.path("run");
        assertThat(run.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(run.path("caseCount").asInt()).isEqualTo(66);
        assertThat(run.path("completedCases").asInt()).isEqualTo(66);
        assertThat(run.path("llmCalls").asInt()).isZero();
        assertThat(run.path("live").asBoolean()).isFalse();
        assertThat(first.path("results")).hasSize(66);
        assertThat(resultRepository.findByRunIdOrderByIdAsc(run.path("id").asText())).hasSize(66);
        assertThat(first.path("config").path("minSimilarity").asDouble()).isEqualTo(0.40);
        assertThat(first.path("config").path("knowledgeBaseFingerprint").asText()).hasSize(16);

        JsonNode m = run.path("metrics");
        assertThat(m.path("answers").isNull()).isTrue();            // no answers in RETRIEVAL mode
        JsonNode r = m.path("retrieval");
        assertThat(r.path("answerableCases").asInt()).isEqualTo(44);
        assertThat(r.path("recallAtK").path("5").asDouble()).isGreaterThanOrEqualTo(0.95);
        assertThat(r.path("recallAtK").path("3").asDouble()).isGreaterThanOrEqualTo(0.90);
        assertThat(r.path("mrr").asDouble()).isGreaterThanOrEqualTo(0.90);
        assertThat(r.path("contextRecall").asDouble()).isGreaterThanOrEqualTo(0.95);
        assertThat(r.path("retrievalFailureRate").asDouble()).isLessThanOrEqualTo(0.05);
        assertThat(m.path("gate").path("answerableBlocked").asInt()).isZero();
        assertThat(m.path("gate").path("abstainCorrect").asInt()).isGreaterThanOrEqualTo(12);
        assertThat(m.path("counts").path("passRate").asDouble()).isGreaterThanOrEqualTo(0.95);

        // a case's detail carries its ranked candidates with relevance marks
        JsonNode sf01 = first.path("results").get(0);
        assertThat(sf01.path("caseId").asText()).isEqualTo("SF-01");
        assertThat(sf01.path("retrieval").get(0).path("rank").asInt()).isEqualTo(1);
        assertThat(sf01.path("retrieval").get(0).has("relevant")).isTrue();

        // repeatable: a second identical run gives identical results and the comparison passes
        JsonNode second = startAndWait("{\"mode\":\"RETRIEVAL\",\"label\":\"gate run 2\"}");
        JsonNode cmp = json.readTree(mvc.perform(get("/api/evaluations/compare")
                .param("baseline", run.path("id").asText()).param("candidate", second.path("run").path("id").asText()))
                .andReturn().getResponse().getContentAsString());
        assertThat(cmp.path("verdict").asText()).isEqualTo("PASS");
        assertThat(cmp.path("commonCases").asInt()).isEqualTo(66);
        assertThat(cmp.path("caseRegressions")).isEmpty();
        assertThat(cmp.path("caseImprovements")).isEmpty();
        assertThat(cmp.path("configChanges")).isEmpty();
        assertThat(cmp.path("warnings")).isEmpty();
        assertThat(second.path("run").path("metrics").path("retrieval")).isEqualTo(r);

        JsonNode list = json.readTree(mvc.perform(get("/api/evaluations/runs").param("limit", "2")).andReturn().getResponse().getContentAsString());
        assertThat(list).hasSize(2);
        assertThat(list.get(0).path("id").asText()).isEqualTo(second.path("run").path("id").asText());   // newest first
    }

    @Test
    void fullRunWithTheLocalProviderGradesAnswersAndCleansUp() throws Exception {
        JsonNode d = startAndWait("{\"mode\":\"FULL\",\"split\":\"HELD_OUT\",\"maxCases\":12}");
        JsonNode run = d.path("run");
        assertThat(run.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(run.path("provider").asText()).isEqualTo("local");
        assertThat(run.path("live").asBoolean()).isFalse();
        assertThat(run.path("caseCount").asInt()).isEqualTo(12);
        assertThat(run.path("llmCalls").asInt()).isPositive();
        assertThat(run.path("totalCost").asDouble()).isZero();
        JsonNode answers = run.path("metrics").path("answers");
        assertThat(answers.path("factScore").isNumber()).isTrue();
        assertThat(answers.path("groundednessRate").isNumber()).isTrue();
        assertThat(answers.path("abstentionAccuracy").isNumber()).isTrue();
        for (JsonNode c : d.path("results")) {
            assertThat(c.path("split").asText()).isEqualTo("HELD_OUT");
            assertThat(c.path("outcome").asText()).isIn("PASS", "FAIL");
            assertThat(c.path("answer").asText()).isNotBlank();
        }
        // the temporary conversations are deleted after each case
        assertThat(conversations.list(EvaluationService.EVAL_USER)).isEmpty();
    }

    /**
     * Phase 2 gate: a FULL run of the whole dataset with the offline extractive provider. Its answers quote retrieved
     * chunks verbatim, so the verifier must never report one of their claims as contradicted, and must support
     * nearly all of them; every answered case carries its per-claim verification.
     */
    @Test
    void fullRunCarriesClaimVerificationAndTheVerifierNeverContradictsVerbatimEvidence() throws Exception {
        JsonNode d = startAndWait("{\"mode\":\"FULL\",\"split\":\"ALL\",\"label\":\"verification gate\"}");
        JsonNode run = d.path("run");
        assertThat(run.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(d.path("config").path("verificationPolicy").asText()).isEqualTo("QUALIFY");
        assertThat(d.path("config").path("verificationMethod").asText()).contains("not semantic");
        assertThat(d.path("config").path("decomposeCompoundQuestions").asBoolean()).isTrue();
        JsonNode v = run.path("metrics").path("verification");
        System.out.println("VERIFICATION GATE " + v);
        assertThat(v.path("verifiedAnswers").asInt()).isPositive();
        assertThat(v.path("claimOutcomes").path("CONTRADICTED").asInt()).isZero();
        assertThat(v.path("falseContradictions").asInt()).isZero();
        assertThat(v.path("withheldAnswers").asInt()).isZero();
        assertThat(v.path("verifierErrors").asInt()).isZero();
        java.util.List<String> missed = new java.util.ArrayList<>();
        for (JsonNode c : d.path("results")) {
            if (c.path("reasons").toString().contains("VERIFIER_MISSED_ERROR")) {
                missed.add(c.path("caseId").asText() + " " + c.path("reasons") + " " + c.path("answer").asText());
            }
        }
        assertThat(v.path("missedErrors").asInt()).as(String.join(" || ", missed)).isZero();
        assertThat(v.path("supportedClaimRate").asDouble()).isGreaterThanOrEqualTo(0.95);
        assertThat(run.path("metrics").path("failuresByStage").has("VERIFICATION")).isFalse();
        for (JsonNode c : d.path("results")) {
            if ("ANSWERED".equals(c.path("responseStatus").asText())) {
                assertThat(c.path("verificationStatus").asText()).as(c.path("caseId").asText()).isNotBlank();
                assertThat(c.path("verification").path("claims").isArray()).isTrue();
            }
        }
    }

    @Test
    void datasetMetadataAndThresholdSweep() throws Exception {
        JsonNode ds = json.readTree(mvc.perform(get("/api/evaluations/dataset")).andReturn().getResponse().getContentAsString());
        assertThat(ds.path("valid").asBoolean()).isTrue();
        assertThat(ds.path("cases").asInt()).isEqualTo(66);
        assertThat(ds.path("sha256").asText()).hasSize(64);
        assertThat(ds.path("byCategory").size()).isEqualTo(7);
        assertThat(ds.path("liveEvaluation").path("enabled").asBoolean()).isFalse();
        assertThat(ds.has("items")).isFalse();
        JsonNode withCases = json.readTree(mvc.perform(get("/api/evaluations/dataset").param("cases", "true")).andReturn().getResponse().getContentAsString());
        assertThat(withCases.path("items")).hasSize(66);

        JsonNode sweep = json.readTree(mvc.perform(post("/api/evaluations/calibration/threshold-sweep")).andReturn().getResponse().getContentAsString());
        assertThat(sweep.path("split").asText()).isEqualTo("CALIBRATION");
        assertThat(sweep.path("cases").asInt()).isEqualTo(ds.path("bySplit").path("CALIBRATION").asInt());
        assertThat(sweep.path("rows")).hasSize(7);
        JsonNode current = null;
        for (JsonNode row : sweep.path("rows")) {
            if (row.path("current").asBoolean()) current = row;
        }
        assertThat(current).isNotNull();
        assertThat(current.path("minSimilarity").asDouble()).isEqualTo(0.40);
        assertThat(current.path("answerableBlocked").asInt()).isZero();
    }

    @Test
    void invalidRequestsAreRejectedWithJsonErrors() throws Exception {
        assertError(post("/api/evaluations/runs").contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"FAST\"}"), 400, "VALIDATION_ERROR");
        assertError(post("/api/evaluations/runs").contentType(MediaType.APPLICATION_JSON).content("{\"maxCases\":100000}"), 400, "VALIDATION_ERROR");
        assertError(get("/api/evaluations/runs/" + UUID.randomUUID()), 404, "NOT_FOUND");
        assertError(get("/api/evaluations/runs/not-a-run-id"), 404, "NOT_FOUND");
        assertError(get("/api/evaluations/compare").param("baseline", UUID.randomUUID().toString()).param("candidate", "x"), 404, "NOT_FOUND");
    }

    @Test
    void onlyOneRunAtATime() throws Exception {
        AtomicBoolean running = (AtomicBoolean) ReflectionTestUtils.getField(service, "running");
        assertThat(running.compareAndSet(false, true)).isTrue();
        try {
            assertError(post("/api/evaluations/runs").contentType(MediaType.APPLICATION_JSON).content("{}"), 409, "EVALUATION_RUNNING");
        } finally {
            running.set(false);
        }
    }

    @Test
    void runsLeftRunningByARestartAreMarkedInterrupted() {
        EvalRun stale = new EvalRun();
        stale.setId(UUID.randomUUID().toString());
        stale.setCreatedAt(Instant.now());
        stale.setStatus(EvalRun.RUNNING);
        stale.setMode("RETRIEVAL");
        stale.setSplit("ALL");
        runRepository.save(stale);

        service.markInterruptedRuns();

        EvalRun after = runRepository.findById(stale.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(EvalRun.INTERRUPTED);
        assertThat(after.getError()).contains("stopped");
    }

    private void assertError(org.springframework.test.web.servlet.RequestBuilder req, int status, String code) throws Exception {
        MockHttpServletResponse r = mvc.perform(req).andReturn().getResponse();
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
        assertThat(json.readTree(r.getContentAsString()).path("error").asText()).isEqualTo(code);
    }
}
