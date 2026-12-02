package com.company.chatbot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Shared Spring context (local extractive provider, in-memory H2, real embeddings and vector search). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected ObjectMapper json;

    protected static String newUser() {
        return "test-" + UUID.randomUUID().toString().substring(0, 12);
    }

    protected MvcResult chatRaw(String user, String conversationId, String message) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("conversationId", conversationId);
        body.put("message", message);
        return mvc.perform(post("/api/chat").header("X-User-Id", user)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    protected JsonNode chat(String user, String conversationId, String message) throws Exception {
        MvcResult r = chatRaw(user, conversationId, message);
        if (r.getResponse().getStatus() != 200) {
            throw new AssertionError("HTTP " + r.getResponse().getStatus() + ": " + r.getResponse().getContentAsString());
        }
        return json.readTree(r.getResponse().getContentAsString());
    }
}
