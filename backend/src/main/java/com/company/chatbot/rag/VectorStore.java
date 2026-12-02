package com.company.chatbot.rag;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exact (brute-force) cosine-similarity vector index held in memory and backed by the persisted
 * {@link KnowledgeChunk} table. For a knowledge base of this size exact search is both the fastest and the most
 * accurate option; the class is the single seam to replace with pgvector/Chroma/FAISS for larger corpora.
 */
@Component
public class VectorStore {

    private final AtomicReference<List<IndexedChunk>> index = new AtomicReference<>(List.of());

    public void replaceAll(List<KnowledgeChunk> chunks) {
        List<IndexedChunk> built = new ArrayList<>();
        for (KnowledgeChunk c : chunks) {
            built.add(new IndexedChunk(c.getId(), c.getSourceFile(), c.getDocumentTitle(), c.getSection(),
                    c.getChunkIndex(), c.getContent(), c.getTokenCount(), normalise(c.vector()),
                    TextUtils.contentWords((c.getSection() == null ? "" : c.getSection() + " ") + c.getContent())));
        }
        index.set(List.copyOf(built));
    }

    public List<ScoredChunk> search(float[] query, int topK) {
        float[] q = normalise(query);
        return index.get().stream()
                .map(c -> new ScoredChunk(c, dot(q, c.vector())))
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .limit(Math.max(0, topK))
                .toList();
    }

    public List<IndexedChunk> all() {
        return index.get();
    }

    public int size() {
        return index.get().size();
    }

    static float[] normalise(float[] v) {
        double norm = 0;
        for (float f : v) {
            norm += f * f;
        }
        norm = Math.sqrt(norm);
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = norm == 0 ? 0 : (float) (v[i] / norm);
        }
        return out;
    }

    static double dot(float[] a, float[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) {
            s += a[i] * b[i];
        }
        return s;
    }
}
