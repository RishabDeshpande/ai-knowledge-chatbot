package com.company.chatbot.rag;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeChunkRepository extends JpaRepository<KnowledgeChunk, String> {

    List<KnowledgeChunk> findBySourceFileOrderByChunkIndex(String sourceFile);

    void deleteBySourceFile(String sourceFile);
}
