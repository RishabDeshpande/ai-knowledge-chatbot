package com.company.chatbot.llm;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.budget.BudgetService;
import com.company.chatbot.usage.RequestStatus;
import com.company.chatbot.usage.UsageRecord;
import com.company.chatbot.usage.UsageRecordRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The asynchronous chat lifecycle with a provider stub whose calls the test completes by hand: requests do not hold
 * the request thread, at most 2 provider calls run and 2 wait, the rest are refused with 503 at once, queued calls
 * expire, provider failures map to the same errors as before, and every request writes exactly one usage record
 * after at most one provider call.
 */
@Import(AsyncChatLifecycleTest.ManualLlmConfig.class)
@TestPropertySource(properties = {
        "ai.concurrency.max-concurrent-calls=2",
        "ai.concurrency.max-queued-calls=2",
        "ai.concurrency.queue-timeout-seconds=1"})
class AsyncChatLifecycleTest extends AbstractIntegrationTest {

    static final LinkedBlockingDeque<CompletableFuture<LlmResponse>> CALLS = new LinkedBlockingDeque<>();
    static final AtomicInteger STARTED = new AtomicInteger();
    static final String Q = "What is the domestic meal reimbursement limit?";
    static final String ANSWER = "Domestic meals are reimbursed up to the policy limit.\nSources: Travel_Policy.txt";

    @TestConfiguration
    static class ManualLlmConfig {
        @Bean
        @Primary
        LlmClient manualLlm() {
            return new LlmClient() {
                @Override public CompletableFuture<LlmResponse> completeAsync(LlmRequest request) {
                    STARTED.incrementAndGet();
                    CompletableFuture<LlmResponse> f = new CompletableFuture<>();
                    CALLS.add(f);
                    return f;   // non-blocking: completed later by the test
                }
                @Override public LlmResponse complete(LlmRequest request) {
                    return completeAsync(request).join();
                }
                @Override public String provider() { return "manual"; }
                @Override public String configurationProblem() { return null; }
            };
        }
    }

    @Autowired LlmDispatcher dispatcher;
    @Autowired BudgetService budgets;
    @Autowired UsageRecordRepository usage;

    @AfterEach
    void drain() {
        CompletableFuture<LlmResponse> f;
        while ((f = CALLS.poll()) != null) {
            f.complete(ok());
        }
    }

    static LlmResponse ok() {
        return new LlmResponse(ANSWER, 300, 40, 340, "manual-model", "manual", "stop");
    }

    private MvcResult start(String user) throws Exception {
        return mvc.perform(post("/api/chat").with(as(user)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("message", Q)))).andReturn();
    }

    private MockHttpServletResponse finish(MvcResult started) throws Exception {
        return mvc.perform(asyncDispatch(started)).andReturn().getResponse();
    }

    private CompletableFuture<LlmResponse> nextCall() throws InterruptedException {
        CompletableFuture<LlmResponse> f = CALLS.poll(5, TimeUnit.SECONDS);
        assertThat(f).as("a provider call was started").isNotNull();
        return f;
    }

    @Test
    void requestsDoNotHoldTheRequestThreadAndConcurrencyIsBounded() throws Exception {
        int before = STARTED.get();
        List<String> users = new ArrayList<>();
        List<MvcResult> pending = new ArrayList<>();
        // Four requests are accepted while no provider call has finished: each perform() returns as soon as the
        // call has been handed over, so the (single) test thread that runs them is never held by the LLM.
        for (int i = 0; i < 4; i++) {
            String u = newUser();
            users.add(u);
            MvcResult r = start(u);
            assertThat(r.getRequest().isAsyncStarted()).isTrue();
            assertThat(r.getResponse().getContentAsString()).isEmpty();
            pending.add(r);
        }
        LlmDispatcher.Stats s = dispatcher.stats();
        assertThat(s.inFlight()).isEqualTo(2);
        assertThat(s.queued()).isEqualTo(2);
        assertThat(STARTED.get() - before).isEqualTo(2);
        // the worst case of each accepted request is reserved against its owner's budget until it finishes
        assertThat(budgets.reservedTokens(users.get(0))).isPositive();

        // a fifth is refused at once with an overload response, recorded once, without a provider call
        String fifth = newUser();
        MockHttpServletResponse overloaded = finish(start(fifth));
        assertThat(overloaded.getStatus()).isEqualTo(503);
        JsonNode body = json.readTree(overloaded.getContentAsString());
        assertThat(body.path("error").asText()).isEqualTo("LLM_OVERLOADED");
        assertThat(overloaded.getHeader("Retry-After")).isNotBlank();
        assertThat(usage.findByUserId(fifth)).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(RequestStatus.ERROR);
            assertThat(r.getTotalTokens()).isZero();
        });
        assertThat(STARTED.get() - before).isEqualTo(2);
        assertThat(budgets.reservedTokens(fifth)).isZero();

        // finishing a call hands its slot to the oldest waiting request
        nextCall().complete(ok());
        JsonNode first = json.readTree(finish(pending.get(0)).getContentAsString());
        assertThat(first.path("usage").path("totalTokens").asLong()).isEqualTo(340);
        assertThat(STARTED.get() - before).isEqualTo(3);
        for (int i = 0; i < 3; i++) {
            nextCall().complete(ok());
        }
        for (int i = 1; i < 4; i++) {
            assertThat(finish(pending.get(i)).getStatus()).isEqualTo(200);
        }
        assertThat(STARTED.get() - before).isEqualTo(4);   // exactly one provider call per accepted request
        for (String u : users) {
            List<UsageRecord> records = usage.findByUserId(u);
            assertThat(records).singleElement().satisfies(r -> {
                assertThat(r.getStatus()).isEqualTo(RequestStatus.SUCCESS);
                assertThat(r.getTotalTokens()).isEqualTo(340);
            });
            assertThat(budgets.reservedTokens(u)).isZero();   // released
        }
        s = dispatcher.stats();
        assertThat(s.inFlight()).isZero();
        assertThat(s.queued()).isZero();
    }

    @Test
    void aRequestThatWaitsTooLongForASlotExpiresWithoutAProviderCall() throws Exception {
        MvcResult a = start(newUser());
        MvcResult b = start(newUser());
        String waiting = newUser();
        MvcResult c = start(waiting);
        int started = STARTED.get();
        assertThat(dispatcher.stats().queued()).isEqualTo(1);

        MockHttpServletResponse expired = finish(c);   // waits for the 1 s queue timeout
        assertThat(expired.getStatus()).isEqualTo(503);
        assertThat(expired.getContentAsString()).contains("LLM_OVERLOADED");
        assertThat(STARTED.get()).isEqualTo(started);
        assertThat(usage.findByUserId(waiting)).singleElement()
                .satisfies(r -> assertThat(r.getStatus()).isEqualTo(RequestStatus.ERROR));
        assertThat(budgets.reservedTokens(waiting)).isZero();

        nextCall().complete(ok());
        nextCall().complete(ok());
        assertThat(finish(a).getStatus()).isEqualTo(200);
        assertThat(finish(b).getStatus()).isEqualTo(200);
        assertThat(dispatcher.stats().inFlight()).isZero();
    }

    @Test
    void providerFailuresAndTimeoutsMapToTheSameErrorsAsBefore() throws Exception {
        String u1 = newUser();
        MvcResult failing = start(u1);
        nextCall().completeExceptionally(new LlmException("LLM provider returned HTTP 500: upstream error", null, 500));
        MockHttpServletResponse r1 = finish(failing);
        assertThat(r1.getStatus()).isEqualTo(502);
        assertThat(r1.getContentAsString()).contains("LLM_ERROR");
        assertThat(usage.findByUserId(u1)).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(RequestStatus.ERROR);
            assertThat(r.getTotalTokens()).isZero();
        });
        assertThat(budgets.reservedTokens(u1)).isZero();

        String u2 = newUser();
        MvcResult timedOut = start(u2);
        nextCall().completeExceptionally(new LlmException("The LLM provider did not respond within 60 s", new java.util.concurrent.TimeoutException()));
        MockHttpServletResponse r2 = finish(timedOut);
        assertThat(r2.getStatus()).isEqualTo(502);
        assertThat(r2.getContentAsString()).contains("did not respond");

        String u3 = newUser();
        MvcResult limited = start(u3);
        nextCall().completeExceptionally(new LlmException("Rate limited by provider", null, 429, 30));
        MockHttpServletResponse r3 = finish(limited);
        assertThat(r3.getStatus()).isEqualTo(503);
        assertThat(r3.getContentAsString()).contains("LLM_RATE_LIMITED");
        assertThat(r3.getHeader("Retry-After")).isEqualTo("30");

        String u4 = newUser();
        MvcResult unexpected = start(u4);
        nextCall().completeExceptionally(new IllegalStateException("secret internal detail"));
        MockHttpServletResponse r4 = finish(unexpected);
        assertThat(r4.getStatus()).isEqualTo(502);
        assertThat(r4.getContentAsString()).doesNotContain("secret internal detail");
        assertThat(usage.findByUserId(u4)).hasSize(1);
        assertThat(dispatcher.stats().inFlight()).isZero();   // failed calls free their slot
    }

    @Test
    void requestsThatNeedNoProviderCallCompleteWithoutTheDispatcher() throws Exception {
        long startedBefore = dispatcher.stats().started();
        String u = newUser();
        MvcResult r = start(u);
        nextCall().complete(ok());
        assertThat(finish(r).getStatus()).isEqualTo(200);
        MvcResult notFound = mvc.perform(post("/api/chat").with(as(u)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("message", "What is the CEO's salary?")))).andReturn();
        assertThat(CALLS).isEmpty();
        MockHttpServletResponse nf = notFound.getRequest().isAsyncStarted() ? finish(notFound) : notFound.getResponse();
        assertThat(json.readTree(nf.getContentAsString()).path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(dispatcher.stats().started() - startedBefore).isEqualTo(1);   // only the answerable question
    }
}
