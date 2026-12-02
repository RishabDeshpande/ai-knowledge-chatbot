package com.company.chatbot.rag;

import com.company.chatbot.config.AiProperties;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/** Vector search + context filtering (similarity threshold, relative cut-off, de-duplication, chunk cap). */
@Service
public class RetrievalService {

    private final EmbeddingService embeddings;
    private final VectorStore vectorStore;
    private final AiProperties properties;

    public RetrievalService(EmbeddingService embeddings, VectorStore vectorStore, AiProperties properties) {
        this.embeddings = embeddings;
        this.vectorStore = vectorStore;
        this.properties = properties;
    }

    public RetrievalResult retrieve(String query, PipelineSettings settings) {
        List<ScoredChunk> candidates = vectorStore.search(embeddings.embed(query), settings.topK());
        List<ScoredChunk> selected = new ArrayList<>();
        int below = 0;
        int duplicates = 0;
        int overCap = 0;
        double best = candidates.isEmpty() ? 0 : candidates.get(0).score();
        for (ScoredChunk c : candidates) {
            if (c.score() < settings.minSimilarity() || c.score() < best - settings.relativeCutoff()) {
                below++;
                continue;
            }
            if (settings.deduplicate() && isDuplicate(c, selected)) {
                duplicates++;
                continue;
            }
            if (selected.size() >= settings.maxContextChunks()) {
                overCap++;
                continue;
            }
            selected.add(c);
        }
        return new RetrievalResult(query, candidates, selected, below, duplicates, overCap);
    }

    private boolean isDuplicate(ScoredChunk candidate, List<ScoredChunk> kept) {
        AiProperties.Retrieval r = properties.getRetrieval();
        for (ScoredChunk k : kept) {
            if (candidate.chunk().content().equalsIgnoreCase(k.chunk().content())) {
                return true;
            }
            if (TextUtils.jaccard(candidate.chunk().words(), k.chunk().words()) >= r.getDedupJaccard()) {
                return true;
            }
            if (VectorStore.dot(candidate.chunk().vector(), k.chunk().vector()) >= r.getDedupSimilarity()) {
                return true;
            }
        }
        return false;
    }
}
