package com.company.chatbot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Known-answer tests: the success criteria from the project requirements. */
class ChatbotKnownAnswerTest extends AbstractIntegrationTest {

    private void assertAnswer(String question, String expectedSource, String expectedText) throws Exception {
        JsonNode r = chat(newUser(), null, question);
        assertThat(r.path("status").asText()).as(question).isEqualTo("ANSWERED");
        assertThat(r.path("answer").asText()).as(question).contains(expectedText);
        assertThat(r.path("sources").toString()).as(question).contains(expectedSource);
        assertThat(r.path("usage").path("inputTokens").asInt()).isPositive();
        assertThat(r.path("usage").path("totalTokens").asInt())
                .isEqualTo(r.path("usage").path("inputTokens").asInt() + r.path("usage").path("outputTokens").asInt());
        assertThat(r.path("conversationId").asText()).isNotBlank();
    }

    @Test
    void annualLeave() throws Exception {
        assertAnswer("How many annual leave days do I get?", "Leave_Policy.txt", "24 working days");
    }

    @Test
    void workFromHome() throws Exception {
        assertAnswer("Can I work from home three days every week?", "Work_From_Home_Policy.txt", "2 working days");
    }

    @Test
    void domesticHotel() throws Exception {
        assertAnswer("What is the domestic hotel reimbursement limit?", "Travel_Policy.txt", "INR 6,000");
    }

    @Test
    void itTicketAcknowledgement() throws Exception {
        assertAnswer("How quickly does IT acknowledge a standard ticket?", "IT_Support_Policy.txt", "1 business day");
    }
}
