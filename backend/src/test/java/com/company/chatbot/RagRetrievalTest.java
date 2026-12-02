package com.company.chatbot;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.experiment.ValidationSet;
import com.company.chatbot.rag.PipelineSettings;
import com.company.chatbot.rag.RetrievalResult;
import com.company.chatbot.rag.RetrievalService;
import com.company.chatbot.rag.VectorStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** RAG retrieval test over the supplied validation questions. */
class RagRetrievalTest extends AbstractIntegrationTest {

    @Autowired RetrievalService retrieval;
    @Autowired ValidationSet validationSet;
    @Autowired AiProperties properties;
    @Autowired VectorStore vectorStore;

    @Test
    void knowledgeBaseIsIngestedWithoutValidationFiles() {
        assertThat(vectorStore.size()).isGreaterThan(25);
        assertThat(vectorStore.all()).extracting(c -> c.sourceFile())
                .doesNotContain("RAG_Validation_Questions.txt", "README_KNOWLEDGE_BASE.txt")
                .contains("Leave_Policy.txt", "Travel_Policy.txt", "IT_Support_Policy.txt");
        // boilerplate lines are cleaned away
        assertThat(vectorStore.all()).noneMatch(c -> c.content().contains("fictional"));
    }

    @Test
    void topChunkComesFromTheExpectedDocumentForEverySupportedQuestion() {
        PipelineSettings settings = PipelineSettings.of(PipelineMode.OPTIMIZED, properties);
        for (ValidationSet.ValidationQuestion q : validationSet.questions()) {
            RetrievalResult r = retrieval.retrieve(q.question(), settings);
            if (q.expectNotFound()) {
                assertThat(r.selected()).as("unsupported question %d should retrieve nothing", q.number()).isEmpty();
            } else {
                assertThat(r.selected()).as("question %d", q.number()).isNotEmpty();
                assertThat(q.expectedSources()).as("question %d top source", q.number())
                        .contains(r.selected().get(0).chunk().sourceFile());
                assertThat(r.selected().size()).isLessThanOrEqualTo(properties.getMaxContextChunks());
            }
        }
    }

    @Test
    void optimizedRetrievalSendsFewerChunksThanBaseline() {
        String q = "How many annual leave days are provided each year?";
        RetrievalResult optimized = retrieval.retrieve(q, PipelineSettings.of(PipelineMode.OPTIMIZED, properties));
        RetrievalResult baseline = retrieval.retrieve(q, PipelineSettings.of(PipelineMode.BASELINE, properties));
        assertThat(baseline.selected().size()).isEqualTo(properties.getBaseline().getTopK());
        assertThat(optimized.selected().size()).isLessThan(baseline.selected().size());
        assertThat(optimized.belowThreshold()).isGreaterThan(0);
    }
}
