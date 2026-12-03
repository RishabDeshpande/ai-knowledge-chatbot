package com.company.chatbot.rag;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.chat.ChatService;
import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Follow-ups that depend on the earlier turn (pronoun / reference) are retrieved with the conversation context.
 * The audit found 8 unsupported ones that passed the relevance gate on the previous topic's evidence; they must now
 * retrieve nothing (so "not found" without an LLM call), while legitimate dependent follow-ups keep their evidence.
 * Real embeddings and vector search.
 */
class DependentFollowUpGuardTest extends AbstractIntegrationTest {

    @Autowired ChatService chatService;
    @Autowired QueryProcessor queryProcessor;
    @Autowired AiProperties properties;

    private RetrievalResult retrieve(String previous, String followUp) {
        // the case really is a dependent follow-up (the guarded path), not a self-contained question
        assertThat(queryProcessor.isSelfContained(queryProcessor.cleanup(followUp))).isFalse();
        return chatService.retrieveInConversation(followUp, List.of(previous),
                PipelineSettings.of(PipelineMode.OPTIMIZED, properties));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "How many annual leave days do I get?|Can I sell them for cash?",
            "How many annual leave days do I get?|Are they taxable?",
            "How many days a week can I work from home?|Does it apply to contractors too?",
            "How many days a week can I work from home?|Will the company pay for my internet for that?",
            "What is the domestic hotel reimbursement limit?|Is it higher in London?",
            "How quickly does IT acknowledge a standard support ticket?|Who is the head of that team?",
            "What is the learning reimbursement limit?|Does it cover an MBA at Harvard?",
            "How quickly does IT acknowledge a standard support ticket?|And for urgent ones?",
    })
    void unsupportedDependentFollowUpsRetrieveNothing(String previous, String followUp) {
        assertThat(retrieve(previous, followUp).selected()).isEmpty();
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "What is the learning reimbursement limit?|Who approves it?|Employee_Benefits.txt",
            "Am I covered by health insurance?|And is learning reimbursement available too?|Employee_Benefits.txt",   // FU-06
            "How many annual leave days do I get?|Can I carry them forward?|Leave_Policy.txt",
    })
    void legitimateDependentFollowUpsKeepTheirEvidence(String previous, String followUp, String document) {
        RetrievalResult r = retrieve(previous, followUp);
        assertThat(r.selected()).isNotEmpty();
        assertThat(r.selected().get(0).chunk().sourceFile()).isEqualTo(document);
    }
}
