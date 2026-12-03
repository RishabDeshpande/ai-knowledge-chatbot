package com.company.chatbot;

import com.company.chatbot.auth.AuthProperties;
import com.company.chatbot.auth.AuthService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Shared Spring context (local extractive provider, in-memory H2, real embeddings and vector search).
 * Test users are real accounts: {@link #newUser()} signs one up and returns its account id; {@link #as(String)}
 * attaches that account's session cookie to a request (the only way a request is authenticated).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {

    protected static final String TEST_PASSWORD = "correct-horse-battery";

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected ObjectMapper json;
    @Autowired
    protected AuthService authService;
    @Autowired
    protected AuthProperties authProperties;

    private final Map<String, Cookie> sessions = new HashMap<>();

    /** Signs up a new account and returns its id (the owner key of its conversations and usage). */
    protected String newUser() {
        AuthService.Session s = authService.signup("user-" + UUID.randomUUID() + "@example.test", TEST_PASSWORD);
        sessions.put(s.user().getId(), new Cookie(authProperties.getCookieName(), s.token()));
        return s.user().getId();
    }

    /** Authenticates a request as {@code user} (an id from {@link #newUser()}, or any label: an account is created for it). */
    protected RequestPostProcessor as(String user) {
        Cookie cookie = sessions.computeIfAbsent(user, label -> {
            AuthService.Session s = authService.signup(
                    label.replaceAll("[^A-Za-z0-9]", "") + "-" + UUID.randomUUID() + "@example.test", TEST_PASSWORD);
            return new Cookie(authProperties.getCookieName(), s.token());
        });
        return request -> {
            request.setCookies(cookie);
            return request;
        };
    }

    /** Performs a request; when the handler completed asynchronously (POST /api/chat), waits for and dispatches the result. */
    protected MvcResult perform(RequestBuilder request) throws Exception {
        MvcResult r = mvc.perform(request).andReturn();
        return r.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(r)).andReturn() : r;
    }

    protected MvcResult chatRaw(String user, String conversationId, String message) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("conversationId", conversationId);
        body.put("message", message);
        return perform(post("/api/chat").with(as(user))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    protected JsonNode chat(String user, String conversationId, String message) throws Exception {
        MvcResult r = chatRaw(user, conversationId, message);
        if (r.getResponse().getStatus() != 200) {
            throw new AssertionError("HTTP " + r.getResponse().getStatus() + ": " + r.getResponse().getContentAsString());
        }
        return json.readTree(r.getResponse().getContentAsString());
    }
}
