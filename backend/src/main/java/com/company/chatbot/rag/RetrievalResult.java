package com.company.chatbot.rag;

import java.util.List;

/**
 * @param candidates         top-K results straight from the vector store
 * @param selected           relevant, de-duplicated chunks (capped at max-context-chunks)
 * @param belowThreshold     candidates dropped for low similarity
 * @param duplicatesRemoved  candidates dropped as duplicates / highly overlapping
 * @param droppedOverCap     candidates dropped because max-context-chunks was reached
 */
public record RetrievalResult(String query, List<ScoredChunk> candidates, List<ScoredChunk> selected,
                              int belowThreshold, int duplicatesRemoved, int droppedOverCap) {

    public double bestScore() {
        return candidates.isEmpty() ? 0.0 : candidates.get(0).score();
    }
}
