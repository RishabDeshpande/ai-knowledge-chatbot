package com.company.chatbot;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.conversation.ChatMessage;
import com.company.chatbot.llm.LlmMessage;
import com.company.chatbot.memory.ConversationMemoryService;
import com.company.chatbot.memory.MemoryContext;
import com.company.chatbot.token.TokenCounter;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationMemoryTest extends AbstractIntegrationTest {

    private final AiProperties props = new AiProperties();
    private final TokenCounter tokens = new TokenCounter(props);
    private final ConversationMemoryService memory = new ConversationMemoryService(tokens, props);

    private static List<ChatMessage> history(int exchanges) {
        List<ChatMessage> h = new ArrayList<>();
        for (int i = 1; i <= exchanges; i++) {
            h.add(ChatMessage.user("c", "Question number " + i + " about the leave policy?", "r" + i));
            h.add(ChatMessage.assistant("c", "Answer number " + i + ". More detail follows here.", "ANSWERED", List.of(), "r" + i, 1, 1, 0.0));
        }
        return h;
    }

    @Test
    void keepsRecentWindowAndSummarisesOlderMessages() {
        MemoryContext m = memory.buildWindowed(history(12), 1200);
        assertThat(m.recentMessagesUsed()).isEqualTo(10); // last 5 exchanges
        assertThat(m.summarizedMessages()).isEqualTo(14);
        assertThat(m.summary()).contains("Question number 1 ").contains("Question number 7 ").doesNotContain("Question number 8 ");
        assertThat(m.messages().get(0).role()).isEqualTo("system");
        assertThat(m.messages().get(m.messages().size() - 1).content()).startsWith("Answer number 12");
        assertThat(m.tokens()).isLessThanOrEqualTo(1200);
    }

    @Test
    void historyTokenBudgetDropsOldestMessagesFirst() {
        MemoryContext m = memory.buildWindowed(history(12), 60);
        assertThat(m.tokens()).isLessThanOrEqualTo(60);
        assertThat(m.droppedMessages()).isPositive();
        List<LlmMessage> verbatim = m.messages().stream().filter(x -> !x.role().equals("system")).toList();
        if (!verbatim.isEmpty()) {
            assertThat(verbatim.get(0).role()).isEqualTo("user"); // exchanges stay aligned
            assertThat(verbatim.get(verbatim.size() - 1).content()).startsWith("Answer number 12");
        }
    }

    @Test
    void baselineSendsEverything() {
        MemoryContext m = memory.buildFull(history(12));
        assertThat(m.recentMessagesUsed()).isEqualTo(24);
        assertThat(m.summary()).isNull();
    }

    @Test
    void blockedBudgetNoticesAreNotReplayedAsHistory() {
        List<ChatMessage> h = history(1);
        h.add(ChatMessage.user("c", "blocked question", "rb"));
        h.add(ChatMessage.assistant("c", "Your daily AI token budget has been reached", "BUDGET_EXCEEDED", List.of(), "rb", 0, 0, 0.0));
        MemoryContext m = memory.buildWindowed(h, 1200);
        assertThat(m.messages()).noneMatch(x -> x.content().contains("budget has been reached"));
    }

    @Test
    void multiTurnFollowUpUsesConversationContext() throws Exception {
        String user = newUser();
        JsonNode first = chat(user, null, "How many annual leave days do I get?");
        JsonNode second = chat(user, first.path("conversationId").asText(), "And how many of those can I carry forward?");
        assertThat(second.path("conversationId").asText()).isEqualTo(first.path("conversationId").asText());
        assertThat(second.path("status").asText()).isEqualTo("ANSWERED");
        assertThat(second.path("answer").asText()).contains("5 unused annual leave days");
        assertThat(second.path("retrieval").path("query").asText()).contains("annual leave");
        assertThat(second.path("memory").path("recentMessagesUsed").asInt()).isEqualTo(2);
        assertThat(second.path("usage").path("breakdown").path("historyTokens").asInt()).isPositive();
    }
}
