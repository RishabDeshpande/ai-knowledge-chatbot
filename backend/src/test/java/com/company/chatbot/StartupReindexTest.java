package com.company.chatbot;

import com.company.chatbot.rag.KnowledgeBaseInitializer;
import com.company.chatbot.rag.KnowledgeChunkRepository;
import com.company.chatbot.rag.VectorStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Regression test (found in the Phase 0 migration rehearsal): when a stored document's hash no longer matches its
 * file, for example after a policy edit or a CRLF/LF line-ending difference between builds, start-up ingestion
 * must re-embed it instead of failing with TransactionRequiredException, which made the application unable to start.
 */
class StartupReindexTest extends AbstractIntegrationTest {

    @Autowired
    KnowledgeBaseInitializer initializer;
    @Autowired
    KnowledgeChunkRepository chunks;
    @Autowired
    VectorStore vectorStore;
    @Autowired
    JdbcTemplate jdbc;

    @Test
    void startupReEmbedsChangedDocumentsAndDropsRemovedOnes() throws Exception {
        int travelChunks = chunks.findBySourceFileOrderByChunkIndex("Travel_Policy.txt").size();
        assertThat(travelChunks).isPositive();
        // A changed document (stale stored hash) and a document that no longer exists (orphaned chunk rows).
        jdbc.update("UPDATE KNOWLEDGE_CHUNK SET FILE_HASH = 'stale-hash' WHERE SOURCE_FILE = 'Travel_Policy.txt'");
        jdbc.update("INSERT INTO KNOWLEDGE_CHUNK(ID, CHUNK_INDEX, CONTENT, CREATED_AT, DOCUMENT_TITLE, EMBEDDING, EMBEDDING_MODEL,"
                + " FILE_HASH, SECTION, SOURCE_FILE, TOKEN_COUNT) SELECT 'orphan-' || ID, CHUNK_INDEX, CONTENT, CREATED_AT,"
                + " 'Retired Policy', EMBEDDING, EMBEDDING_MODEL, 'h', SECTION, 'Retired_Policy.txt', TOKEN_COUNT"
                + " FROM KNOWLEDGE_CHUNK WHERE SOURCE_FILE = 'Leave_Policy.txt'");

        assertThatCode(initializer::afterSingletonsInstantiated).doesNotThrowAnyException();

        assertThat(chunks.findBySourceFileOrderByChunkIndex("Travel_Policy.txt")).hasSize(travelChunks)
                .allSatisfy(c -> assertThat(c.getFileHash()).isNotEqualTo("stale-hash"));
        assertThat(chunks.findBySourceFileOrderByChunkIndex("Retired_Policy.txt")).isEmpty();
        assertThat(vectorStore.size()).isEqualTo((int) chunks.count());
        // Retrieval still finds the re-embedded document.
        assertThat(chat(newUser(), null, "What is the domestic hotel limit?").path("sources").toString()).contains("Travel_Policy.txt");
    }
}
