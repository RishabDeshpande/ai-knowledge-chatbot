package com.company.chatbot;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.usage.UsageRecord;
import com.company.chatbot.usage.UsageRecordRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** max-input-tokens / max-history-tokens / max-output-tokens are enforced by trimming context and history. */
class TokenLimitTest extends AbstractIntegrationTest {

    @Autowired AiProperties properties;
    @Autowired UsageRecordRepository usage;
    @Autowired com.company.chatbot.ratelimit.RateLimitService rateLimits;

    private final int origInput = 4000;
    private final int origHistory = 1200;

    @AfterEach
    void restore() {
        properties.setMaxInputTokens(origInput);
        properties.setMaxHistoryTokens(origHistory);
        properties.setMaxOutputTokens(500);
    }

    @Test
    void promptNeverExceedsMaxInputTokensAndHistoryIsTrimmed() throws Exception {
        properties.setMaxInputTokens(400);
        properties.setMaxHistoryTokens(120);
        properties.setMaxOutputTokens(64);
        String user = newUser();
        String conversation = null;
        String[] questions = {
                "How many annual leave days are provided each year?", "How many sick leave days are provided?",
                "What is the domestic hotel reimbursement limit?", "What is the domestic meal reimbursement limit?",
                "How quickly should IT acknowledge a standard ticket?", "Does IT ever ask for an employee password?",
                "Are personal expenses generally reimbursable?", "What are the WFH core hours?"};
        for (String q : questions) {
            rateLimits.reset(); // this test sends more than the per-minute limit; rate limiting is tested separately
            JsonNode r = chat(user, conversation, q);
            conversation = r.path("conversationId").asText();
            assertThat(r.path("usage").path("breakdown").path("estimatedInputTokens").asInt()).isLessThanOrEqualTo(400);
            assertThat(r.path("usage").path("breakdown").path("historyTokens").asInt()).isLessThanOrEqualTo(120);
            assertThat(r.path("usage").path("maxOutputTokens").asInt()).isLessThanOrEqualTo(64);
        }
        List<UsageRecord> records = usage.findByConversationIdOrderByIdAsc(conversation);
        assertThat(records).allMatch(r -> r.getEstimatedInputTokens() <= 400);
        assertThat(records).anyMatch(r -> r.getHistoryMessagesDropped() > 0 || r.getHistoryMessagesSummarized() > 0);
    }

    @Test
    void contextIsTrimmedWhenInputBudgetIsTiny() throws Exception {
        properties.setMaxInputTokens(340); // just above system prompt + question + prompt-overhead-tokens
        JsonNode r = chat(newUser(), null, "How soon should travel expenses normally be submitted?");
        assertThat(r.path("usage").path("breakdown").path("estimatedInputTokens").asInt()).isLessThanOrEqualTo(340);
        assertThat(r.path("retrieval").path("chunksUsed").asInt()).isGreaterThanOrEqualTo(1);
    }
}
