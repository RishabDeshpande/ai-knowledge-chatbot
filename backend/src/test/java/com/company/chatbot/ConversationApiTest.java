package com.company.chatbot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Controller tests: conversation lifecycle, ownership and input validation. */
class ConversationApiTest extends AbstractIntegrationTest {

    @Test
    void createAskHistoryClearDelete() throws Exception {
        String user = newUser();
        String created = mvc.perform(post("/api/conversations").header("X-User-Id", user))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(created).path("id").asText();

        chat(user, id, "What is the domestic meal reimbursement limit?");
        chat(user, id, "Are personal expenses generally reimbursable?");

        mvc.perform(get("/api/conversations/" + id).header("X-User-Id", user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(4))
                .andExpect(jsonPath("$.messages[0].role").value("USER"))
                .andExpect(jsonPath("$.messages[1].role").value("ASSISTANT"))
                .andExpect(jsonPath("$.messages[1].sources[0]").value("Travel_Policy.txt"))
                .andExpect(jsonPath("$.title").value("What is the domestic meal reimbursement limit?"))
                .andExpect(jsonPath("$.usage.requests").value(2));

        mvc.perform(get("/api/conversations").header("X-User-Id", user))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id));

        // another user cannot see it
        mvc.perform(get("/api/conversations/" + id).header("X-User-Id", newUser())).andExpect(status().isNotFound());

        mvc.perform(post("/api/conversations/" + id + "/clear").header("X-User-Id", user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(0));

        mvc.perform(delete("/api/conversations/" + id).header("X-User-Id", user)).andExpect(status().isOk());
        mvc.perform(get("/api/conversations/" + id).header("X-User-Id", user)).andExpect(status().isNotFound());
    }

    @Test
    void chatCreatesConversationWhenIdMissing() throws Exception {
        JsonNode r = chat(newUser(), null, "How many sick leave days are provided?");
        assertThat(r.path("conversationId").asText()).hasSize(36);
        assertThat(r.path("answer").asText()).contains("12 working days");
    }

    @Test
    void validationErrors() throws Exception {
        String user = newUser();
        mvc.perform(post("/api/chat").header("X-User-Id", user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"   \"}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        mvc.perform(post("/api/chat").header("X-User-Id", user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"" + "a".repeat(2001) + "\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/chat").header("X-User-Id", user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"hi\",\"conversationId\":\"../../etc\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/chat").header("X-User-Id", user).contentType(MediaType.APPLICATION_JSON)
                .content("not json")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/chat").header("X-User-Id", user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"hi\",\"conversationId\":\"does-not-exist\"}")).andExpect(status().isNotFound());
    }

    @Test
    void securityHeadersAndNoSecretsInConfig() throws Exception {
        String body = mvc.perform(get("/api/config"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("X-Content-Type-Options", "nosniff"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body.toLowerCase()).doesNotContain("apikey").doesNotContain("api-key").doesNotContain("api_key");
    }
}
