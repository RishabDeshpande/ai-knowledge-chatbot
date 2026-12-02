package com.company.chatbot.rag;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;

/** Persisted chunk + embedding (the durable side of the vector store). */
@Entity
@Table(name = "knowledge_chunk", indexes = @Index(name = "idx_chunk_source", columnList = "sourceFile"))
public class KnowledgeChunk {

    @Id
    private String id;
    @Column(nullable = false)
    private String sourceFile;
    private String documentTitle;
    private String section;
    private int chunkIndex;
    @Column(columnDefinition = "TEXT", nullable = false)
    private String content;
    private int tokenCount;
    private String fileHash;
    private String embeddingModel;
    @Lob
    @Column(nullable = false)
    private byte[] embedding;
    private Instant createdAt;

    protected KnowledgeChunk() { }

    public KnowledgeChunk(DraftChunk draft, String fileHash, String embeddingModel, float[] vector) {
        this.id = draft.sourceFile() + "#" + draft.index();
        this.sourceFile = draft.sourceFile();
        this.documentTitle = draft.documentTitle();
        this.section = draft.section();
        this.chunkIndex = draft.index();
        this.content = draft.content();
        this.tokenCount = draft.tokenCount();
        this.fileHash = fileHash;
        this.embeddingModel = embeddingModel;
        this.embedding = toBytes(vector);
        this.createdAt = Instant.now();
    }

    static byte[] toBytes(float[] v) {
        ByteBuffer buf = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float f : v) {
            buf.putFloat(f);
        }
        return buf.array();
    }

    public float[] vector() {
        ByteBuffer buf = ByteBuffer.wrap(embedding).order(ByteOrder.LITTLE_ENDIAN);
        float[] v = new float[embedding.length / 4];
        for (int i = 0; i < v.length; i++) {
            v[i] = buf.getFloat();
        }
        return v;
    }

    public String getId() { return id; }
    public String getSourceFile() { return sourceFile; }
    public String getDocumentTitle() { return documentTitle; }
    public String getSection() { return section; }
    public int getChunkIndex() { return chunkIndex; }
    public String getContent() { return content; }
    public int getTokenCount() { return tokenCount; }
    public String getFileHash() { return fileHash; }
    public String getEmbeddingModel() { return embeddingModel; }
    public Instant getCreatedAt() { return createdAt; }
}
