package com.company.chatbot.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ingestion: load -> clean -> chunk -> embed -> persist -> index.
 * Runs at start-up (see {@link KnowledgeBaseInitializer}). Documents whose content hash and embedding model are unchanged reuse their stored
 * embeddings, so restarts are fast and the database stays the source of truth for the vector store.
 */
@Service
public class KnowledgeBaseService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseService.class);

    private final DocumentLoader loader;
    private final DocumentChunker chunker;
    private final EmbeddingService embeddings;
    private final KnowledgeChunkRepository repository;
    private final VectorStore vectorStore;
    private volatile Instant lastIndexedAt;
    private volatile List<DocumentInfo> documents = List.of();

    public record DocumentInfo(String fileName, String title, int chunks, int tokens, String fileHash) { }

    public record IngestionReport(int documents, int chunks, int reEmbeddedDocuments, int reusedDocuments,
                                  int removedDocuments, String embeddingModel, Instant indexedAt) { }

    public KnowledgeBaseService(DocumentLoader loader, DocumentChunker chunker, EmbeddingService embeddings,
                                KnowledgeChunkRepository repository, VectorStore vectorStore) {
        this.loader = loader;
        this.chunker = chunker;
        this.embeddings = embeddings;
        this.repository = repository;
        this.vectorStore = vectorStore;
    }

    /**
     * Start-up ingestion. Transactional itself because it calls {@link #ingest} on {@code this}, which bypasses the
     * Spring proxy: without this, re-embedding a changed document at start-up failed with TransactionRequiredException.
     */
    @Transactional
    public void initialise() {
        IngestionReport report = ingest(false);
        log.info("Knowledge base ready: {} documents, {} chunks ({} re-embedded, {} reused)",
                report.documents(), report.chunks(), report.reEmbeddedDocuments(), report.reusedDocuments());
    }

    @Transactional
    public synchronized IngestionReport ingest(boolean force) {
        List<SourceDocument> docs = loader.loadAll();
        Set<String> present = new HashSet<>();
        int reEmbedded = 0;
        int reused = 0;
        List<DocumentInfo> infos = new ArrayList<>();
        for (SourceDocument doc : docs) {
            present.add(doc.fileName());
            List<KnowledgeChunk> existing = repository.findBySourceFileOrderByChunkIndex(doc.fileName());
            boolean upToDate = !force && !existing.isEmpty() && existing.stream().allMatch(c ->
                    doc.fileHash().equals(c.getFileHash()) && embeddings.modelName().equals(c.getEmbeddingModel()));
            List<KnowledgeChunk> stored;
            if (upToDate) {
                stored = existing;
                reused++;
            } else {
                repository.deleteBySourceFile(doc.fileName());
                repository.flush();
                List<DraftChunk> drafts = chunker.chunk(doc);
                List<float[]> vectors = embeddings.embedAll(drafts.stream().map(DraftChunk::embeddingText).toList());
                stored = new ArrayList<>();
                for (int i = 0; i < drafts.size(); i++) {
                    stored.add(new KnowledgeChunk(drafts.get(i), doc.fileHash(), embeddings.modelName(), vectors.get(i)));
                }
                repository.saveAll(stored);
                reEmbedded++;
            }
            infos.add(new DocumentInfo(doc.fileName(), doc.title(), stored.size(),
                    stored.stream().mapToInt(KnowledgeChunk::getTokenCount).sum(), doc.fileHash()));
        }
        Map<String, Boolean> removed = new LinkedHashMap<>();
        for (KnowledgeChunk c : repository.findAll()) {
            if (!present.contains(c.getSourceFile())) {
                removed.put(c.getSourceFile(), true);
            }
        }
        removed.keySet().forEach(repository::deleteBySourceFile);
        repository.flush();

        List<KnowledgeChunk> all = repository.findAll();
        vectorStore.replaceAll(all);
        this.documents = List.copyOf(infos);
        this.lastIndexedAt = Instant.now();
        return new IngestionReport(docs.size(), all.size(), reEmbedded, reused, removed.size(),
                embeddings.modelName(), lastIndexedAt);
    }

    public List<DocumentInfo> documents() {
        return documents;
    }

    public Instant lastIndexedAt() {
        return lastIndexedAt;
    }

    public String embeddingModel() {
        return embeddings.modelName();
    }
}
