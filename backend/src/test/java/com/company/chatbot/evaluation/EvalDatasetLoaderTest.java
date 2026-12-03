package com.company.chatbot.evaluation;

import com.company.chatbot.evaluation.EvalDataset.Behavior;
import com.company.chatbot.evaluation.EvalDataset.Category;
import com.company.chatbot.evaluation.EvalDataset.EvalCase;
import com.company.chatbot.evaluation.EvalDataset.Split;
import com.company.chatbot.rag.IndexedChunk;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class EvalDatasetLoaderTest {

    private final EvalDatasetLoader loader = new EvalDatasetLoader(new EvaluationProperties(), new ObjectMapper());

    private static String dataset(String cases) {
        return "{\"name\":\"t\",\"version\":\"1.0.0\",\"cases\":[" + cases + "]}";
    }

    private static final String SF = "{\"id\":\"SF-01\",\"category\":\"SINGLE_FACT\",\"split\":\"CALIBRATION\",\"behavior\":\"ANSWER\","
            + "\"turns\":[\"How many days?\"],\"evidence\":[[\"Leave_Policy.txt#Annual Leave\"]],\"facts\":[[\"24\"]]}";

    @Test
    void bundledDatasetIsValidAndBalanced() {
        EvalDataset d = loader.dataset();
        assertThat(d.problems()).isEmpty();
        assertThat(d.version()).matches("\\d+\\.\\d+\\.\\d+");
        assertThat(d.cases()).hasSize(66);
        assertThat(d.cases().stream().map(EvalCase::id).distinct()).hasSize(66);
        Map<String, Long> byCategory = d.countBy(EvalCase::category);
        assertThat(byCategory.keySet()).containsExactlyInAnyOrder(
                java.util.Arrays.stream(Category.values()).map(Enum::name).toArray(String[]::new));
        // every category has calibration AND held-out cases, so tuning never sees a whole category
        for (Category c : Category.values()) {
            Set<Split> splits = d.cases().stream().filter(x -> x.category() == c).map(EvalCase::split).collect(Collectors.toSet());
            assertThat(splits).as(c.name()).containsExactlyInAnyOrder(Split.CALIBRATION, Split.HELD_OUT);
        }
        long held = d.cases(Split.HELD_OUT).size();
        assertThat(held).isGreaterThan(d.cases().size() / 2);
        assertThat(d.cases().stream().filter(c -> c.behavior() == Behavior.ABSTAIN)).hasSizeGreaterThanOrEqualTo(15);
    }

    @Test
    void hashIgnoresLineEndings() {
        String lf = dataset(SF).replace(",", ",\n");
        assertThat(loader.load(lf).sha256()).isEqualTo(loader.load(lf.replace("\n", "\r\n")).sha256());
        assertThat(loader.load(lf).sha256()).isNotEqualTo(loader.load(lf.replace("24", "25")).sha256());
    }

    @Test
    void structuralProblemsAreReported() {
        String dup = dataset(SF + "," + SF);
        assertThat(loader.load(dup).problems()).anyMatch(p -> p.contains("duplicate id"));

        String abstainWithFacts = dataset(SF.replace("\"ANSWER\"", "\"ABSTAIN\""));
        assertThat(loader.load(abstainWithFacts).problems()).anyMatch(p -> p.contains("ABSTAIN cases must not"));

        String answerWithoutFacts = dataset(SF.replace(",\"facts\":[[\"24\"]]", ""));
        assertThat(loader.load(answerWithoutFacts).problems()).anyMatch(p -> p.contains("need 'evidence' and 'facts'"));

        String multiDocOneDoc = dataset(SF.replace("SINGLE_FACT", "MULTI_DOC").replace("SF-01", "MD-01"));
        assertThat(loader.load(multiDocOneDoc).problems()).anyMatch(p -> p.contains("2+ documents"));

        String multiChunkOneGroup = dataset(SF.replace("SINGLE_FACT", "MULTI_CHUNK").replace("SF-01", "MC-01"));
        assertThat(loader.load(multiChunkOneGroup).problems()).anyMatch(p -> p.contains("2+ evidence groups"));

        String followUpOneTurn = dataset(SF.replace("SINGLE_FACT", "FOLLOW_UP").replace("SF-01", "FU-01"));
        assertThat(loader.load(followUpOneTurn).problems()).anyMatch(p -> p.contains("at least 2 turns"));

        String outOfScopeAnswer = dataset(SF.replace("SINGLE_FACT", "OUT_OF_SCOPE").replace("SF-01", "OS-01"));
        assertThat(loader.load(outOfScopeAnswer).problems()).anyMatch(p -> p.contains("must expect ABSTAIN"));

        assertThat(loader.load(dataset(SF.replace("CALIBRATION", "TRAIN"))).problems()).anyMatch(p -> p.contains("invalid split"));
        assertThat(loader.load(dataset(SF.replace("Leave_Policy.txt#Annual Leave", "no-section"))).problems())
                .anyMatch(p -> p.contains("Document.txt#Section"));
        assertThat(loader.load(dataset(SF.replace("SF-01", "x"))).problems()).anyMatch(p -> p.contains("id must look like"));
        assertThat(loader.load(dataset(SF.replace("How many days?", "x".repeat(2001)))).problems()).anyMatch(p -> p.contains("2000"));
        assertThat(loader.load("{not json").problems()).containsExactly("dataset is not valid JSON");
        assertThat(loader.load("{\"name\":\"t\",\"version\":\"1\",\"cases\":[]}").problems())
                .anyMatch(p -> p.contains("MAJOR.MINOR.PATCH")).anyMatch(p -> p.contains("no 'cases'"));
        // an invalid case is excluded, valid ones are kept
        EvalDataset partial = loader.load(dataset(SF + "," + SF.replace("SF-01", "SF-02").replace("\"ANSWER\"", "\"MAYBE\"")));
        assertThat(partial.valid()).isFalse();
        assertThat(partial.cases()).extracting(EvalCase::id).containsExactly("SF-01");
    }

    @Test
    void evidenceMustNameIndexedChunks() {
        EvalDataset d = loader.load(dataset(SF));
        IndexedChunk annual = chunk("Leave_Policy.txt", "Annual Leave");
        IndexedChunk other = chunk("Leave_Policy.txt", "Sick Leave");
        assertThat(EvalDatasetLoader.problemsAgainstIndex(d, List.of(annual))).isEmpty();
        assertThat(EvalDatasetLoader.problemsAgainstIndex(d, List.of(other)))
                .containsExactly("SF-01: evidence 'Leave_Policy.txt#Annual Leave' is not a chunk of the indexed knowledge base");
    }

    static IndexedChunk chunk(String source, String section) {
        return new IndexedChunk(source + "#" + section, source, source, section, 0, section + " text", 5, new float[]{1f}, Set.of());
    }
}
