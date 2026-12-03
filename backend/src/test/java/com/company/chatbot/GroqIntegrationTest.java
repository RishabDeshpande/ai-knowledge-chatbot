package com.company.chatbot;

import com.company.chatbot.auth.AuthProperties;
import com.company.chatbot.auth.AuthService;
import com.company.chatbot.usage.RequestStatus;
import jakarta.servlet.http.Cookie;
import java.util.HashMap;
import java.util.Map;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import com.company.chatbot.usage.UsageRecord;
import com.company.chatbot.usage.UsageRecordRepository;
import com.company.chatbot.usage.UsageSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Groq provider path against a LOCAL STUB of Groq's OpenAI-compatible Chat Completions API (no network, no real key).
 * Verifies request format, auth, model, Groq-specific parameters, actual-usage parsing (incl. reasoning tokens),
 * cost, and error handling (401, 404 model_not_found, 429, empty answer, timeout).
 * Real-API checks are done manually and reported separately.
 */
@SpringBootTest(properties = {
        "ai.provider=groq", "ai.model=openai/gpt-oss-120b", "ai.groq.api-key=test-key", "ai.groq.timeout-seconds=2",
        "spring.datasource.url=jdbc:h2:mem:groq-test;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GroqIntegrationTest {

    enum Scenario { OK, UNAUTHORIZED, MODEL_NOT_FOUND, RATE_LIMITED, RATE_LIMITED_ONCE, EMPTY_LENGTH, SLOW }

    static final HttpServer server;
    static final AtomicReference<Scenario> scenario = new AtomicReference<>(Scenario.OK);
    static final AtomicReference<String> lastBody = new AtomicReference<>();
    static final AtomicReference<String> lastAuth = new AtomicReference<>();
    static final AtomicReference<String> lastPath = new AtomicReference<>();

    static final String OK_BODY = """
            {"id":"chatcmpl-groq123","object":"chat.completion","model":"openai/gpt-oss-120b",
             "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant",
               "content":"Eligible employees receive 24 working days of annual leave per calendar year.\\nSources: Leave_Policy.txt"}}],
             "usage":{"queue_time":0.01,"prompt_tokens":850,"prompt_time":0.002,"completion_tokens":120,"completion_time":0.05,
                      "total_tokens":970,"total_time":0.052,"completion_tokens_details":{"reasoning_tokens":40}}}
            """;

    static {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/openai/v1/chat/completions", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            int status = 200;
            String response = OK_BODY;
            switch (scenario.get()) {
                case UNAUTHORIZED -> { status = 401; response = "{\"error\":{\"message\":\"Invalid API Key\",\"type\":\"invalid_request_error\",\"code\":\"invalid_api_key\"}}"; }
                case MODEL_NOT_FOUND -> { status = 404; response = "{\"error\":{\"message\":\"The model `x` does not exist or you do not have access to it.\",\"code\":\"model_not_found\"}}"; }
                case RATE_LIMITED -> { status = 429; response = "{\"error\":{\"message\":\"Rate limit reached for model `openai/gpt-oss-120b` in organization `org_01abcDEF` service tier `on_demand` on tokens per minute (TPM)\",\"code\":\"rate_limit_exceeded\"}}";
                    exchange.getResponseHeaders().add("retry-after", "7"); }
                case RATE_LIMITED_ONCE -> {
                    scenario.set(Scenario.OK); // next call succeeds
                    status = 429; response = "{\"error\":{\"message\":\"Rate limit reached\"}}";
                    exchange.getResponseHeaders().add("retry-after", "1");
                }
                case EMPTY_LENGTH -> response = """
                        {"id":"chatcmpl-empty","model":"openai/gpt-oss-120b",
                         "choices":[{"index":0,"finish_reason":"length","message":{"role":"assistant","content":""}}],
                         "usage":{"prompt_tokens":600,"completion_tokens":500,"total_tokens":1100,"completion_tokens_details":{"reasoning_tokens":500}}}
                        """;
                case SLOW -> { try { Thread.sleep(3500); } catch (InterruptedException ignored) { } }
                default -> { }
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(status, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } catch (IOException ignored) {
                // client gave up (timeout scenario)
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("ai.groq.base-url", () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/openai/v1");
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @AfterEach
    void reset() {
        scenario.set(Scenario.OK);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UsageRecordRepository usage;

    @Autowired AuthService auth;
    @Autowired AuthProperties authProperties;
    private final Map<String, String> tokens = new HashMap<>();

    /** Asks as a signed-in account; waits for the asynchronous chat response. */
    private MvcResult ask(String user, String question) throws Exception {
        MvcResult r = mvc.perform(post("/api/chat").cookie(new Cookie(authProperties.getCookieName(), tokens.get(user)))
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"" + question + "\"}")).andReturn();
        return r.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(r)).andReturn() : r;
    }

    /** A new account; returns its id (the owner key of its usage records). */
    private String user() {
        AuthService.Session s = auth.signup("groq-" + UUID.randomUUID() + "@example.test", "correct-horse-battery");
        tokens.put(s.user().getId(), s.token());
        return s.user().getId();
    }

    @Test
    void sendsGroqRequestAndUsesActualUsageAndModelPricing() throws Exception {
        String user = user();
        JsonNode r = json.readTree(ask(user, "How many annual leave days do I get?").getResponse().getContentAsString());

        assertThat(r.path("provider").asText()).isEqualTo("groq");
        assertThat(r.path("model").asText()).isEqualTo("openai/gpt-oss-120b");
        assertThat(r.path("answer").asText()).isEqualTo("Eligible employees receive 24 working days of annual leave per calendar year.");
        assertThat(r.path("sources").get(0).asText()).isEqualTo("Leave_Policy.txt");
        JsonNode u = r.path("usage");
        assertThat(u.path("inputTokens").asInt()).isEqualTo(850);
        assertThat(u.path("outputTokens").asInt()).isEqualTo(120);
        assertThat(u.path("totalTokens").asInt()).isEqualTo(970);
        assertThat(u.path("reasoningTokens").asInt()).isEqualTo(40);
        assertThat(u.path("usageSource").asText()).isEqualTo("ACTUAL");
        // per-model Groq pricing from application.yml: $0.00033 / $0.00071 per 1K tokens
        assertThat(u.path("estimatedCost").asDouble()).isCloseTo(850 * 0.00033 / 1000 + 120 * 0.00071 / 1000, within(1e-12));

        // request contract
        assertThat(lastPath.get()).isEqualTo("/openai/v1/chat/completions");
        assertThat(lastAuth.get()).isEqualTo("Bearer test-key");
        JsonNode sent = json.readTree(lastBody.get());
        assertThat(sent.path("model").asText()).isEqualTo("openai/gpt-oss-120b");
        assertThat(sent.path("max_completion_tokens").asInt()).isEqualTo(500);
        assertThat(sent.has("max_tokens")).isFalse();
        assertThat(sent.path("reasoning_effort").asText()).isEqualTo("low");
        assertThat(sent.path("include_reasoning").asBoolean(true)).isFalse();
        assertThat(sent.path("temperature").asDouble()).isEqualTo(0.1);
        assertThat(sent.has("n")).isFalse();
        assertThat(sent.has("logprobs")).isFalse();
        assertThat(sent.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(sent.path("messages").get(0).has("name")).isFalse();
        String userMsg = sent.path("messages").get(sent.path("messages").size() - 1).path("content").asText();
        assertThat(userMsg).contains("<document source=\"Leave_Policy.txt\">").contains("24 working days")
                .contains("Question: How many annual leave days do I get?").doesNotContain("Travel_Policy.txt");

        // persisted record
        UsageRecord rec = usage.findByUserId(user).get(0);
        assertThat(rec.getStatus()).isEqualTo(RequestStatus.SUCCESS);
        assertThat(rec.getUsageSource()).isEqualTo(UsageSource.ACTUAL);
        assertThat(rec.getProvider()).isEqualTo("groq");
        assertThat(rec.getProviderRequestId()).isEqualTo("chatcmpl-groq123");
        assertThat(rec.getInputTokens()).isEqualTo(850);
        assertThat(rec.getReasoningTokens()).isEqualTo(40);
        assertThat(rec.getEstimatedInputTokens()).isPositive().isNotEqualTo(850);
        assertThat(rec.getCreatedAt()).isNotNull();
        assertThat(rec.getConversationId()).isEqualTo(r.path("conversationId").asText());
    }

    @Test
    void unsupportedQuestionNeverCallsGroq() throws Exception {
        lastBody.set(null);
        JsonNode r = json.readTree(ask(user(), "What is the CEO's salary?").getResponse().getContentAsString());
        assertThat(r.path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(lastBody.get()).isNull();
    }

    @Test
    void invalidCredentialsReturn502WithoutFabricatedUsage() throws Exception {
        scenario.set(Scenario.UNAUTHORIZED);
        String user = user();
        MvcResult res = ask(user, "How many sick leave days are provided?");
        assertThat(res.getResponse().getStatus()).isEqualTo(502);
        assertThat(res.getResponse().getContentAsString()).contains("authentication failed - check GROQ_API_KEY")
                .doesNotContain("test-key");
        assertThat(usage.findByUserId(user)).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(RequestStatus.ERROR);
            assertThat(r.getTotalTokens()).isZero();
            assertThat(r.getEstimatedCost()).isZero();
            assertThat(r.getUsageSource()).isEqualTo(UsageSource.NONE);
        });
    }

    @Test
    void unknownModelIsReported() throws Exception {
        scenario.set(Scenario.MODEL_NOT_FOUND);
        MvcResult res = ask(user(), "What is the domestic meal reimbursement limit?");
        assertThat(res.getResponse().getStatus()).isEqualTo(502);
        assertThat(res.getResponse().getContentAsString()).contains("model or endpoint not found").contains("does not exist");
    }

    @Test
    void providerRateLimitReturns503WithRetryHint() throws Exception {
        scenario.set(Scenario.RATE_LIMITED);
        MvcResult res = ask(user(), "What are the WFH core hours?");
        assertThat(res.getResponse().getStatus()).isEqualTo(503);
        assertThat(res.getResponse().getContentAsString()).contains("LLM_RATE_LIMITED").contains("retry after 7 s")
                .contains("tokens per minute").doesNotContain("org_01abcDEF");
    }

    @Test
    void shortRetryAfterIsRetriedOnceAutomatically() throws Exception {
        scenario.set(Scenario.RATE_LIMITED_ONCE);
        JsonNode r = json.readTree(ask(user(), "What is the domestic hotel reimbursement limit?").getResponse().getContentAsString());
        assertThat(r.path("status").asText()).isEqualTo("ANSWERED");
        assertThat(r.path("usage").path("usageSource").asText()).isEqualTo("ACTUAL");
    }

    @Test
    void emptyAnswerAtTokenLimitIsAnErrorButBilledTokensAreRecorded() throws Exception {
        scenario.set(Scenario.EMPTY_LENGTH);
        String user = user();
        MvcResult res = ask(user, "Does IT ever ask for an employee password?");
        assertThat(res.getResponse().getStatus()).isEqualTo(502);
        assertThat(res.getResponse().getContentAsString()).contains("LLM_EMPTY_ANSWER").contains("output-token limit");
        List<UsageRecord> recs = usage.findByUserId(user);
        assertThat(recs).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(RequestStatus.ERROR);
            assertThat(r.getUsageSource()).isEqualTo(UsageSource.ACTUAL);
            assertThat(r.getTotalTokens()).isEqualTo(1100);
            assertThat(r.getEstimatedCost()).isCloseTo(600 * 0.00033 / 1000 + 500 * 0.00071 / 1000, within(1e-12));
        });
    }

    @Test
    void timeoutIsReported() throws Exception {
        scenario.set(Scenario.SLOW);
        MvcResult res = ask(user(), "Who is covered by group health insurance?");
        assertThat(res.getResponse().getStatus()).isEqualTo(502);
        assertThat(res.getResponse().getContentAsString()).contains("did not respond within 2 s");
    }
}
