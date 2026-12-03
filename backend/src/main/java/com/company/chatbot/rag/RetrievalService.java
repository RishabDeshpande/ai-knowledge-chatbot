package com.company.chatbot.rag;

import com.company.chatbot.config.AiProperties;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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

    /**
     * Combines the retrievals of the sub-questions of one compound question. Each sub-question passed the relevance
     * filter on its own; the selections are interleaved round-robin (best of each sub-question first), de-duplicated
     * and capped at max-context-chunks, so the prompt never grows. Candidates are interleaved the same way (unique
     * chunks), for the ranking metrics, and the filter counters are recomputed over that merged list.
     */
    public RetrievalResult merge(List<RetrievalResult> parts, PipelineSettings settings) {
        if (parts.size() == 1) {
            return parts.get(0);
        }
        List<ScoredChunk> candidates = interleave(parts.stream().map(RetrievalResult::candidates).toList(), Integer.MAX_VALUE, false);
        List<List<ScoredChunk>> selections = parts.stream().map(RetrievalResult::selected).toList();
        List<ScoredChunk> selected = interleave(selections, settings.maxContextChunks(), settings.deduplicate());
        // Counters describe the merged, de-duplicated candidate list, so they add up:
        // candidates = below threshold + duplicates + over the cap + selected.
        int eligible = interleave(selections, Integer.MAX_VALUE, false).size();
        int duplicates = parts.stream().mapToInt(RetrievalResult::duplicatesRemoved).sum() + (eligible - interleave(selections, Integer.MAX_VALUE, settings.deduplicate()).size());
        int overCap = parts.stream().mapToInt(RetrievalResult::droppedOverCap).sum()
                + Math.max(0, interleave(selections, Integer.MAX_VALUE, settings.deduplicate()).size() - selected.size());
        int below = Math.max(0, candidates.size() - selected.size() - duplicates - overCap);
        String query = String.join(" | ", parts.stream().map(RetrievalResult::query).toList());
        return new RetrievalResult(query, candidates, selected, below, duplicates, overCap);
    }

    /**
     * Keeps only the selected chunks that {@code ownQuestion} itself is related to (cosine similarity of the question
     * alone ≥ {@code minOwnSimilarity}). Used for a follow-up that names its own subject: the conversation context may
     * re-rank or disambiguate its evidence, but a chunk that only the earlier turn points to is not evidence for it.
     * Dropped chunks are counted as below the threshold.
     */
    public RetrievalResult requireOwnRelevance(RetrievalResult contextual, String ownQuestion, double minOwnSimilarity) {
        if (contextual.selected().isEmpty()) {
            return contextual;
        }
        float[] own = VectorStore.normalise(embeddings.embed(ownQuestion));
        List<ScoredChunk> kept = contextual.selected().stream()
                .filter(c -> VectorStore.dot(own, c.chunk().vector()) >= minOwnSimilarity)
                .toList();
        int dropped = contextual.selected().size() - kept.size();
        return new RetrievalResult(contextual.query(), contextual.candidates(), kept,
                contextual.belowThreshold() + dropped, contextual.duplicatesRemoved(), contextual.droppedOverCap());
    }

    /**
     * Lexical guard for a follow-up that depends on the earlier turn ("Are they taxable?"): it is retrieved together
     * with the conversation context, so the context alone can make its evidence pass the relevance gate. The evidence
     * is kept only if more than half of the follow-up's own content words occur in it (a word matches a word of the
     * evidence with the same first five letters, so "approves" matches "approval"). A follow-up without content
     * words of its own ("How many?", fillers such as "too" do not count) is unaffected. Otherwise nothing is selected and the answer is "not found".
     */
    public RetrievalResult requireOwnWordsCovered(RetrievalResult contextual, String ownQuestion) {
        Set<String> own = new java.util.LinkedHashSet<>(TextUtils.contentWords(ownQuestion));
        own.removeAll(FOLLOW_UP_FILLERS);
        if (contextual.selected().isEmpty() || own.isEmpty()) {
            return contextual;
        }
        Set<String> evidence = new java.util.HashSet<>();
        for (ScoredChunk c : contextual.selected()) {
            for (String w : TextUtils.contentWords(c.chunk().documentTitle() + " " + c.chunk().section() + " "
                    + c.chunk().content())) {
                evidence.add(prefix(w));
            }
        }
        long covered = own.stream().filter(w -> evidence.contains(prefix(w))).count();
        if (covered * 2 > own.size()) {
            return contextual;
        }
        return new RetrievalResult(contextual.query(), contextual.candidates(), List.of(),
                contextual.belowThreshold() + contextual.selected().size(), contextual.duplicatesRemoved(),
                contextual.droppedOverCap());
    }

    /** Discourse words of follow-ups that say nothing about the subject ("...available too?", "...the other one?"). */
    private static final Set<String> FOLLOW_UP_FILLERS = Set.of("too", "also", "either", "still", "else", "again",
            "instead", "one", "other", "same", "well", "just", "only", "ok", "okay");

    private static String prefix(String w) {
        return w.length() > 5 ? w.substring(0, 5) : w;
    }

    private List<ScoredChunk> interleave(List<List<ScoredChunk>> lists, int cap, boolean dedup) {
        List<ScoredChunk> out = new ArrayList<>();
        java.util.Set<String> ids = new java.util.HashSet<>();
        int longest = lists.stream().mapToInt(List::size).max().orElse(0);
        for (int i = 0; i < longest && out.size() < cap; i++) {
            for (List<ScoredChunk> l : lists) {
                if (i >= l.size() || out.size() >= cap) {
                    continue;
                }
                ScoredChunk c = l.get(i);
                if (!ids.add(c.chunk().id()) || (dedup && isDuplicate(c, out))) {
                    continue;
                }
                out.add(c);
            }
        }
        return out;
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
