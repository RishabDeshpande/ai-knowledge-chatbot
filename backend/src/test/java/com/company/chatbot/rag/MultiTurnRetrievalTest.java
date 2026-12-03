package com.company.chatbot.rag;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.chat.ChatService;
import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.conversation.ChatMessage;
import com.company.chatbot.conversation.ConversationService;
import com.company.chatbot.conversation.MessageRole;
import com.company.chatbot.usage.UsageRecord;
import com.company.chatbot.usage.UsageRecordRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Context-aware retrieval for follow-up questions, through the real chat pipeline (real embeddings and vector search,
 * offline extractive provider). The tests check what is RETRIEVED for the follow-up (the evidence chunks), that the
 * chat request used exactly that retrieval, and what is CITED, not merely that the history reaches the prompt.
 * The offline answerer quotes a chunk only when it shares two words with the question, so some answers below are
 * NOT_FOUND although the right evidence was retrieved; generation is not what these tests measure.
 */
class MultiTurnRetrievalTest extends AbstractIntegrationTest {

    @Autowired UsageRecordRepository usage;
    @Autowired QueryProcessor queryProcessor;
    @Autowired ChatService chatService;
    @Autowired ConversationService conversations;
    @Autowired AiProperties properties;

    /** One turn: the retrieval chat() will perform for it, then the chat response. */
    record Turn(List<String> evidence, JsonNode response) {
        String status() { return response.path("status").asText(); }
        List<String> sources() {
            List<String> out = new ArrayList<>();
            response.path("sources").forEach(s -> out.add(s.asText()));
            return out;
        }
    }

    private Turn ask(String user, String conversationId, String question) throws Exception {
        List<String> earlier = conversationId == null ? List.of() : conversations.messages(conversationId).stream()
                .filter(m -> m.getRole() == MessageRole.USER).map(ChatMessage::getContent).toList();
        RetrievalResult expected = chatService.retrieveInConversation(question, earlier,
                PipelineSettings.of(PipelineMode.OPTIMIZED, properties));
        JsonNode r = chat(user, conversationId, question);
        // the chat request embedded the same query and used the same chunks
        assertThat(r.path("retrieval").path("query").asText()).isEqualTo(expected.query());
        assertThat(r.path("retrieval").path("chunksUsed").asInt()).isEqualTo(expected.selected().size());
        assertCitationsConsistent(r);
        return new Turn(expected.selected().stream()
                .map(c -> c.chunk().sourceFile() + "#" + c.chunk().section()).toList(), r);
    }

    /** Answered: sources and citations name the same documents, all of them among the retrieved evidence. */
    private static void assertCitationsConsistent(JsonNode r) {
        List<String> sources = new ArrayList<>();
        r.path("sources").forEach(s -> sources.add(s.asText()));
        List<String> cited = new ArrayList<>();
        r.path("citations").forEach(c -> cited.add(c.path("source").asText()));
        if ("ANSWERED".equals(r.path("status").asText())) {
            assertThat(sources).isNotEmpty();
            assertThat(cited).containsAll(sources);
            assertThat(sources).containsAll(cited);
        } else {
            assertThat(sources).isEmpty();
            assertThat(cited).isEmpty();
        }
    }

    @Test
    void followUpRetrievesTheNewTopicWithinThePreviousContext() throws Exception {
        String user = newUser();
        Turn first = ask(user, null, "What is the hotel reimbursement limit?");
        String conv = first.response().path("conversationId").asText();
        assertThat(first.evidence()).first().isEqualTo("Travel_Policy.txt#Domestic Hotel Reimbursement");

        // "meals" alone is below the relevance threshold (0.399): the conversation context makes it retrievable
        assertThat(chatService.retrieve("What about meals?", null, PipelineSettings.of(PipelineMode.OPTIMIZED, properties))
                .selected()).isEmpty();
        Turn meals = ask(user, conv, "What about meals?");
        assertThat(meals.response().path("retrieval").path("query").asText())
                .isEqualTo("What is the hotel reimbursement limit? What about meals?");
        assertThat(meals.evidence()).first().isEqualTo("Travel_Policy.txt#Domestic Meal Reimbursement");
        assertThat(meals.status()).isEqualTo("ANSWERED");
        assertThat(meals.sources()).containsExactly("Travel_Policy.txt");
        assertThat(meals.response().path("answer").asText()).contains("1,200");

        // a chained follow-up keeps the topic of the two earlier turns
        Turn perDay = ask(user, conv, "And is that per day?");
        assertThat(perDay.response().path("retrieval").path("query").asText())
                .isEqualTo("What is the hotel reimbursement limit? What about meals? And is that per day?");
        assertThat(perDay.evidence()).contains("Travel_Policy.txt#Domestic Meal Reimbursement")
                .allMatch(e -> e.startsWith("Travel_Policy.txt"));
    }

    @Test
    void pronounsAreResolvedAgainstThePreviousTurns() throws Exception {
        String user = newUser();
        String conv = ask(user, null, "How many annual leave days do I get?").response().path("conversationId").asText();
        Turn carry = ask(user, conv, "Can I carry them forward?");
        assertThat(carry.evidence()).first().isEqualTo("Leave_Policy.txt#Carry Forward");
        assertThat(carry.status()).isEqualTo("ANSWERED");
        assertThat(carry.sources()).containsExactly("Leave_Policy.txt");
        assertThat(carry.response().path("answer").asText()).contains("Up to 5 unused annual leave days");

        // two pronoun follow-ups in a row: with only the previous question, "Who approves it?" retrieved the IT
        // access-request clause ("How do I request it? Who approves it?")
        String conv2 = ask(user, null, "Is learning reimbursement available?").response().path("conversationId").asText();
        Turn request = ask(user, conv2, "How do I request it?");
        assertThat(request.evidence()).containsExactly("Employee_Benefits.txt#Learning Reimbursement");
        Turn approves = ask(user, conv2, "Who approves it?");
        assertThat(approves.response().path("retrieval").path("query").asText())
                .isEqualTo("Is learning reimbursement available? How do I request it? Who approves it?");
        assertThat(approves.evidence()).containsExactly("Employee_Benefits.txt#Learning Reimbursement");
        assertThat(approves.sources()).doesNotContain("IT_Support_Policy.txt");
    }

    @Test
    void followUpAcrossDocumentsUsesTheNewDocumentOnly() throws Exception {
        String user = newUser();
        String conv = ask(user, null, "What are the WFH core hours?").response().path("conversationId").asText();

        Turn hotel = ask(user, conv, "What about the hotel reimbursement?");
        assertThat(hotel.evidence()).first().isEqualTo("Travel_Policy.txt#Domestic Hotel Reimbursement");
        assertThat(hotel.evidence()).noneMatch(e -> e.startsWith("Work_From_Home_Policy.txt"));
        assertThat(hotel.status()).isEqualTo("ANSWERED");
        assertThat(hotel.sources()).containsExactly("Travel_Policy.txt");
        assertThat(hotel.response().path("answer").asText()).contains("6,000");

        Turn meal = ask(user, conv, "And the meal reimbursement?");
        assertThat(meal.evidence()).first().isEqualTo("Travel_Policy.txt#Domestic Meal Reimbursement");
        assertThat(meal.evidence()).noneMatch(e -> e.startsWith("Work_From_Home_Policy.txt"));
        assertThat(meal.sources()).containsExactly("Travel_Policy.txt");
        assertThat(meal.response().path("answer").asText()).contains("1,200");
    }

    @Test
    void aFollowUpThatChangesTheSubjectRanksItsOwnEvidenceFirst() throws Exception {
        String user = newUser();
        String conv = ask(user, null, "How many annual leave days do I get?").response().path("conversationId").asText();
        ask(user, conv, "Can I carry them forward?");
        // previously Carry Forward (0.555) ranked above Sick Leave (0.458) for this follow-up
        Turn sick = ask(user, conv, "What about sick leave?");
        assertThat(sick.evidence()).first().isEqualTo("Leave_Policy.txt#Sick Leave");
        assertThat(sick.response().path("answer").asText()).contains("12 working days of sick leave");

        // "What about the hotel limit?" after a WFH question: only the hotel clause, not the WFH core hours
        // (another user: the test profile allows 5 chat requests per minute per user)
        String user2 = newUser();
        String conv2 = ask(user2, null, "What are the WFH core hours?").response().path("conversationId").asText();
        assertThat(ask(user2, conv2, "What about the hotel limit?").evidence())
                .containsExactly("Travel_Policy.txt#Domestic Hotel Reimbursement");

        // a new question that is not a follow-up is retrieved on its own, without the earlier topic
        Turn other = ask(user, conv, "Who is covered by group health insurance?");
        assertThat(other.response().path("retrieval").path("query").asText()).isEqualTo("Who is covered by group health insurance?");
        assertThat(other.evidence()).containsExactly("Employee_Benefits.txt#Health Insurance");
        assertThat(other.sources()).containsExactly("Employee_Benefits.txt");
    }

    @Test
    void unsupportedFollowUpsAbstainWithoutAnLlmCall() throws Exception {
        String user = newUser();
        String conv = ask(user, null, "What is the hotel reimbursement limit?").response().path("conversationId").asText();

        // before the fix, the hotel chunks (0.651 with the previous question prepended) passed the relevance gate
        for (String q : List.of("What about the CEO's salary?", "And what is the company revenue?",
                "What about the number of employees in the company?")) {
            Turn t = ask(user, conv, q);
            assertThat(t.evidence()).as(q).isEmpty();
            assertThat(t.status()).as(q).isEqualTo("NOT_FOUND");
            assertThat(t.response().path("sources").size()).as(q).isZero();
            assertThat(t.response().path("usage").path("usageSource").asText()).as(q).isEqualTo("NONE");
            assertThat(t.response().path("usage").path("totalTokens").asInt()).as(q).isZero();
        }
        List<UsageRecord> records = usage.findByConversationIdOrderByIdAsc(conv);
        assertThat(records).hasSize(4);
        assertThat(records.subList(1, 4)).allSatisfy(rec -> {
            assertThat(rec.getUsageSource().name()).isEqualTo("NONE");   // no LLM call, no tokens, no cost
            assertThat(rec.getTotalTokens()).isZero();
            assertThat(rec.getEstimatedCost()).isZero();
        });

        // the conversation still answers a supported follow-up afterwards
        Turn meals = ask(user, conv, "What about meals per day?");
        assertThat(meals.evidence()).containsExactly("Travel_Policy.txt#Domestic Meal Reimbursement");
        assertThat(meals.sources()).containsExactly("Travel_Policy.txt");
    }

    @Test
    void followUpClassification() {
        assertThat(queryProcessor.isSelfContained("What about sick leave?")).isTrue();
        assertThat(queryProcessor.isSelfContained("What about the CEO's salary?")).isTrue();
        assertThat(queryProcessor.isSelfContained("What about meals?")).isFalse();          // one content word
        assertThat(queryProcessor.isSelfContained("Can I carry them forward?")).isFalse();  // pronoun
        assertThat(queryProcessor.isSelfContained("Should I report incidents there?")).isFalse();

        List<String> chain = List.of("Is learning reimbursement available?", "How do I request it?");
        assertThat(queryProcessor.conversationContext("Who approves it?", chain))
                .isEqualTo("Is learning reimbursement available? How do I request it?");
        // a self-contained follow-up anchors the topic: the turn before it is not included
        assertThat(queryProcessor.conversationContext("How do I apply for it?",
                List.of("How many annual leave days do I get?", "What about sick leave?"))).isEqualTo("What about sick leave?");
        // not a follow-up, or nothing earlier: no context
        assertThat(queryProcessor.conversationContext("How many sick leave days are provided?", chain)).isNull();
        assertThat(queryProcessor.conversationContext("What about meals?", List.of())).isNull();
        // bounded: at most MAX_CONTEXT_TURNS earlier questions, however long the chain
        assertThat(queryProcessor.conversationContext("And that?", List.of("a b c d?", "And it?", "And this?", "And those?")))
                .isEqualTo("And this? And those?");
    }
}
