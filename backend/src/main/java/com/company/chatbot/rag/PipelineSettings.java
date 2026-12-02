package com.company.chatbot.rag;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;

/** The effective knobs for one request, derived from the pipeline mode. */
public record PipelineSettings(PipelineMode mode, int topK, double minSimilarity, double relativeCutoff,
                               boolean deduplicate, int maxContextChunks, boolean enforceTokenBudgets,
                               boolean fullHistory, int maxInputTokens, int maxHistoryTokens, int maxOutputTokens) {

    public static PipelineSettings of(PipelineMode mode, AiProperties p) {
        if (mode == PipelineMode.BASELINE) {
            // Unoptimized: many chunks, no relevance filter, no dedup, entire history, larger output limit.
            return new PipelineSettings(mode, p.getBaseline().getTopK(), -1.0, 2.0, false,
                    p.getBaseline().getTopK(), false, true, Integer.MAX_VALUE, Integer.MAX_VALUE,
                    p.getBaseline().getMaxOutputTokens());
        }
        return new PipelineSettings(mode, p.getRetrieval().getTopK(), p.getRetrieval().getMinSimilarity(),
                p.getRetrieval().getRelativeCutoff(), true, p.getMaxContextChunks(), true, false,
                p.getMaxInputTokens(), p.getMaxHistoryTokens(), p.getMaxOutputTokens());
    }
}
