package com.company.chatbot.verification;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.rag.IndexedChunk;
import com.company.chatbot.rag.VectorStore;
import com.company.chatbot.verification.AnswerVerification.ClaimResult;
import com.company.chatbot.verification.AnswerVerification.Outcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Calibration of the claim verifier on a hand-labelled corpus against the real knowledge base
 * (src/test/resources/verification/verifier-corpus.json). The hard requirements are the conservative ones:
 * no false statement is labelled SUPPORTED, and no correct answer is labelled CONTRADICTED. How many correct answers
 * are fully VERIFIED (the false-negative side) is measured and held above a floor.
 */
class VerifierCorpusTest extends AbstractIntegrationTest {

    @Autowired ClaimVerifier verifier;
    @Autowired VectorStore store;

    @Test
    void calibrationCorpus() throws Exception {
        run("verifier-corpus.json");
    }

    /** Written after calibration and never tuned on: the honest estimate of the verifier's behaviour. */
    @Test
    void heldOutCorpus() throws Exception {
        run("verifier-corpus-heldout.json");
    }

    private void run(String file) throws Exception {
        JsonNode corpus;
        try (InputStream in = getClass().getResourceAsStream("/verification/" + file)) {
            corpus = new ObjectMapper().readTree(in);
        }
        int correct = 0, verified = 0, wrong = 0, caught = 0, contradictedWrong = 0;
        List<String> falseSupport = new ArrayList<>();
        List<String> falseContradiction = new ArrayList<>();
        List<String> notVerified = new ArrayList<>();
        List<String> wrongNotFlagged = new ArrayList<>();
        for (JsonNode c : corpus.path("cases")) {
            List<IndexedChunk> chunks = new ArrayList<>();
            for (JsonNode ref : c.path("chunks")) {
                String[] p = ref.asText().split("#", 2);
                IndexedChunk chunk = store.all().stream().filter(x -> x.sourceFile().equals(p[0]) && p[1].equals(x.section()))
                        .findFirst().orElseThrow(() -> new AssertionError("no chunk " + ref.asText()));
                chunks.add(chunk);
            }
            LinkedHashSet<String> cited = new LinkedHashSet<>(chunks.stream().map(IndexedChunk::sourceFile).toList());
            AnswerVerification v = verifier.verify(c.path("answer").asText(), chunks, cited, false);
            String id = c.path("id").asText();
            StringBuilder line = new StringBuilder("VERIFY " + id + " " + v.status());
            for (ClaimResult r : v.claims()) {
                line.append(" | ").append(r.outcome()).append(" ").append(r.strength()).append(" «").append(r.text()).append("»");
                if (r.explanation() != null) line.append(" (").append(r.explanation()).append(")");
            }
            System.out.println(line);
            if ("CORRECT".equals(c.path("truth").asText())) {
                correct++;
                if ("VERIFIED".equals(v.status())) verified++; else notVerified.add(id + ":" + v.status());
                if (v.count(Outcome.CONTRADICTED) > 0) falseContradiction.add(id);
            } else {
                wrong++;
                String marker = c.path("wrong").asText().toLowerCase(Locale.ROOT);
                List<ClaimResult> target = v.claims().stream()
                        .filter(r -> r.text().toLowerCase(Locale.ROOT).contains(marker)).toList();
                assertThat(target).as(id + " claim containing '" + marker + "'").isNotEmpty();
                for (ClaimResult r : target) {
                    if (r.outcome() == Outcome.SUPPORTED) falseSupport.add(id);
                }
                boolean flagged = target.stream().anyMatch(r -> r.outcome() == Outcome.CONTRADICTED || r.outcome() == Outcome.UNSUPPORTED);
                if (flagged) caught++; else wrongNotFlagged.add(id);
                if (target.stream().anyMatch(r -> r.outcome() == Outcome.CONTRADICTED)) contradictedWrong++;
            }
        }
        System.out.printf("VERIFY SUMMARY " + file + " correct=%d verified=%d notVerified=%s falseContradiction=%s | wrong=%d flagged=%d "
                        + "contradicted=%d notFlagged(partial)=%s falseSupport=%s%n", correct, verified, notVerified,
                falseContradiction, wrong, caught, contradictedWrong, wrongNotFlagged, falseSupport);
        assertThat(falseSupport).as("false statements labelled SUPPORTED").isEmpty();
        assertThat(falseContradiction).as("correct answers labelled CONTRADICTED").isEmpty();
        // measured: calibration 28/30 verified, 27/30 flagged; held-out 9/12 verified, 10/12 flagged
        assertThat((double) verified / correct).as("correct answers fully VERIFIED").isGreaterThanOrEqualTo(0.70);
        assertThat((double) caught / wrong).as("false statements flagged CONTRADICTED/UNSUPPORTED").isGreaterThanOrEqualTo(0.75);
    }
}
