package com.company.chatbot.rag;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Plain unit test (no Spring context) for the PDF requirement "remove duplicate or highly overlapping chunks before
 * sending them to the LLM". The vector store is stubbed so each duplicate rule (identical text, token overlap,
 * embedding similarity) is exercised on its own; vectors are orthogonal unless a case wants them similar.
 */
class ChunkDeduplicationTest {

    private final AiProperties ai = new AiProperties();

    private static float[] axis(int i) {
        float[] v = new float[6];
        v[i] = 1f;
        return v;
    }

    private static ScoredChunk chunk(String id, String content, Set<String> words, float[] vector, double score) {
        return new ScoredChunk(new IndexedChunk(id, "Leave_Policy.txt", "Leave Policy", "Annual Leave", 0, content,
                10, vector, words), score);
    }

    private static final Set<String> LEAVE_WORDS = Set.of("annual", "leave", "24", "days", "per", "year", "employees",
            "accrue", "monthly", "carry");

    private final ScoredChunk original = chunk("a", "Annual leave is 24 days per year.", LEAVE_WORDS, axis(0), 0.90);
    /** Same text, different id and case: the duplicated-document case. */
    private final ScoredChunk identicalText = chunk("a-copy", "ANNUAL LEAVE IS 24 DAYS PER YEAR.", Set.of("x"), axis(1), 0.89);
    /** Different text, 9 of 10 words shared: Jaccard 0.9, above the 0.80 threshold. */
    private final ScoredChunk highOverlap = chunk("a-reworded", "Employees accrue 24 days of annual leave per year.",
            Set.of("annual", "leave", "24", "days", "per", "year", "employees", "accrue", "monthly"), axis(2), 0.88);
    /** Different words, same embedding direction: cosine 1.0, above the 0.92 threshold. */
    private final ScoredChunk sameMeaning = chunk("a-paraphrase", "Staff get two dozen holiday days each year.",
            Set.of("staff", "two", "dozen", "holiday"), axis(0), 0.87);
    private final ScoredChunk distinct = chunk("b", "Sick leave is 12 days per year.",
            Set.of("sick", "leave", "12", "days", "per", "year"), axis(3), 0.80);

    private RetrievalService serviceReturning(List<ScoredChunk> results) {
        VectorStore store = new VectorStore() {
            @Override
            public List<ScoredChunk> search(float[] query, int topK) {
                return results;
            }
        };
        EmbeddingService embeddings = new EmbeddingService() {
            public float[] embed(String text) { return axis(5); }
            public List<float[]> embedAll(List<String> texts) { return texts.stream().map(this::embed).toList(); }
            public String modelName() { return "stub"; }
        };
        return new RetrievalService(embeddings, store, ai);
    }

    /** Optimized settings with the relevance filter and cap opened up, so only de-duplication removes chunks. */
    private PipelineSettings settings(boolean deduplicate) {
        return new PipelineSettings(PipelineMode.OPTIMIZED, 10, 0.0, 2.0, deduplicate, 10, true, false,
                Integer.MAX_VALUE, Integer.MAX_VALUE, 256);
    }

    @Test
    void duplicateAndHighlyOverlappingChunksAreRemovedBeforeThePrompt() {
        RetrievalService retrieval = serviceReturning(List.of(original, identicalText, highOverlap, sameMeaning, distinct));

        RetrievalResult rr = retrieval.retrieve("how much annual leave?", settings(true));

        assertThat(rr.selected()).extracting(s -> s.chunk().id()).containsExactly("a", "b");
        assertThat(rr.duplicatesRemoved()).isEqualTo(3);
        assertThat(rr.belowThreshold() + rr.duplicatesRemoved() + rr.droppedOverCap() + rr.selected().size())
                .isEqualTo(rr.candidates().size());
    }

    @Test
    void theOptimizedModeDeduplicatesAndTheBaselineDoesNot() {
        assertThat(PipelineSettings.of(PipelineMode.OPTIMIZED, ai).deduplicate()).isTrue();
        assertThat(PipelineSettings.of(PipelineMode.BASELINE, ai).deduplicate()).isFalse();

        RetrievalResult rr = serviceReturning(List.of(original, identicalText, highOverlap, sameMeaning, distinct))
                .retrieve("how much annual leave?", settings(false));
        assertThat(rr.selected()).hasSize(5);
        assertThat(rr.duplicatesRemoved()).isZero();
    }

    @Test
    void duplicatesAcrossSubQuestionsOfACompoundQuestionAreRemovedWhenMerged() {
        RetrievalService retrieval = serviceReturning(List.of());
        RetrievalResult first = new RetrievalResult("annual leave", List.of(original, distinct), List.of(original, distinct), 0, 0, 0);
        RetrievalResult second = new RetrievalResult("leave days", List.of(identicalText), List.of(identicalText), 0, 0, 0);

        RetrievalResult merged = retrieval.merge(List.of(first, second), settings(true));

        assertThat(merged.selected()).extracting(s -> s.chunk().id()).containsExactly("a", "b");
        assertThat(merged.duplicatesRemoved()).isEqualTo(1);
    }
}
