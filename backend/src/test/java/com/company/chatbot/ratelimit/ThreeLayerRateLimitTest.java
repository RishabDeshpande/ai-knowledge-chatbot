package com.company.chatbot.ratelimit;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.config.RateLimitProperties;
import com.company.chatbot.llm.LlmClient;
import com.company.chatbot.llm.LlmRequest;
import com.company.chatbot.llm.LlmResponse;
import com.company.chatbot.llm.LocalExtractiveClient;
import com.company.chatbot.usage.RequestStatus;
import com.company.chatbot.usage.UsageRecordRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The three chat limits (per user, per IP, global) and the login/sign-up limits, each tested on its own with the
 * others raised out of the way, through the real filter chain. A counting LLM client proves that a rejected
 * request never reaches the provider.
 */
@Import(ThreeLayerRateLimitTest.CountingLlmConfig.class)
class ThreeLayerRateLimitTest extends AbstractIntegrationTest {

    static final AtomicInteger LLM_CALLS = new AtomicInteger();
    static final String Q = "What is the domestic meal reimbursement limit?";

    @TestConfiguration
    static class CountingLlmConfig {
        @Bean
        @Primary
        LlmClient countingLlm() {
            LocalExtractiveClient local = new LocalExtractiveClient();
            return new LlmClient() {
                @Override public LlmResponse complete(LlmRequest request) {
                    LLM_CALLS.incrementAndGet();
                    return local.complete(request);
                }
                @Override public String provider() { return "local"; }
                @Override public String configurationProblem() { return null; }
            };
        }
    }

    @Autowired RateLimitProperties props;
    @Autowired RateLimitService rateLimits;
    @Autowired UsageRecordRepository usage;

    @BeforeEach
    void wide() {
        limits(1000, 1000, 1000, 1000);
    }

    @AfterEach
    void restore() {
        limits(5, 100000, 100000, 100000);   // application-test.yml values
        props.setClientIpHeader("");
    }

    private void limits(int user, int ip, int global, int authIp) {
        props.setRequestsPerMinute(user);
        props.setIpRequestsPerMinute(ip);
        props.setGlobalRequestsPerMinute(global);
        props.setAuthIpRequestsPerMinute(authIp);
        rateLimits.reset();
    }

    private static RequestPostProcessor from(String ip) {
        return r -> {
            r.setRemoteAddr(ip);
            return r;
        };
    }

    private MockHttpServletResponse chatFrom(String user, String ip) throws Exception {
        return perform(post("/api/chat").with(as(user)).with(from(ip)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("message", Q)))).getResponse();
    }

    private void assertRejected(MockHttpServletResponse r, String scope) throws Exception {
        assertThat(r.getStatus()).isEqualTo(429);
        assertThat(r.getContentType()).startsWith("application/json");
        long retry = Long.parseLong(r.getHeader("Retry-After"));
        assertThat(retry).isBetween(1L, 60L);
        JsonNode body = json.readTree(r.getContentAsString());
        assertThat(body.path("status").asInt()).isEqualTo(429);
        assertThat(body.path("error").asText()).isEqualTo("RATE_LIMITED");
        assertThat(body.path("limit").asText()).isEqualTo(scope);
        assertThat(body.path("retryAfterSeconds").asLong()).isEqualTo(retry);
        assertThat(body.path("message").asText()).isNotBlank();
    }

    @Test
    void perUserLimitIsKeyedByTheSignedInAccount() throws Exception {
        limits(2, 1000, 1000, 1000);
        String alice = newUser();
        assertThat(chatFrom(alice, "10.1.0.1").getStatus()).isEqualTo(200);
        assertThat(chatFrom(alice, "10.1.0.2").getStatus()).isEqualTo(200);   // a new IP does not reset it
        int calls = LLM_CALLS.get();
        assertRejected(chatFrom(alice, "10.1.0.3"), "PER_USER");
        assertThat(LLM_CALLS.get()).isEqualTo(calls);                         // no provider call
        assertThat(usage.findByUserId(alice)).filteredOn(r -> r.getStatus() == RequestStatus.RATE_LIMITED).hasSize(1);
        // another account on the same address is unaffected
        assertThat(chatFrom(newUser(), "10.1.0.3").getStatus()).isEqualTo(200);
    }

    @Test
    void perIpLimitCoversAllAccountsFromOneAddress() throws Exception {
        limits(1000, 3, 1000, 1000);
        for (int i = 0; i < 3; i++) {
            assertThat(chatFrom(newUser(), "10.2.0.1").getStatus()).isEqualTo(200);
        }
        int calls = LLM_CALLS.get();
        assertRejected(chatFrom(newUser(), "10.2.0.1"), "PER_IP");   // a fresh account does not help
        assertThat(LLM_CALLS.get()).isEqualTo(calls);
        assertThat(chatFrom(newUser(), "10.2.0.2").getStatus()).isEqualTo(200);   // another address is unaffected
    }

    @Test
    void globalLimitCapsTheWholeApplication() throws Exception {
        limits(1000, 1000, 3, 1000);
        for (int i = 0; i < 3; i++) {
            assertThat(chatFrom(newUser(), "10.3.0." + i).getStatus()).isEqualTo(200);
        }
        int calls = LLM_CALLS.get();
        String late = newUser();
        assertRejected(chatFrom(late, "10.3.1.1"), "GLOBAL");   // new user, new address: still refused
        assertThat(LLM_CALLS.get()).isEqualTo(calls);
        assertThat(usage.findByUserId(late)).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(RequestStatus.RATE_LIMITED);
            assertThat(r.getTotalTokens()).isZero();
        });
    }

    @Test
    void unauthenticatedRequestsDoNotUseUpTheGlobalAllowance() throws Exception {
        limits(1000, 1000, 1, 1000);
        for (int i = 0; i < 3; i++) {
            MockHttpServletResponse r = perform(post("/api/chat").with(from("10.4.0." + i)).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("message", Q)))).getResponse();
            assertThat(r.getStatus()).isEqualTo(401);
        }
        assertThat(chatFrom(newUser(), "10.4.1.1").getStatus()).isEqualTo(200);
    }

    @Test
    void layersAreIndependentAndOnlyAdmittedRequestsCount() {
        RateLimitProperties p = new RateLimitProperties();
        p.setRequestsPerMinute(2);
        p.setIpRequestsPerMinute(3);
        p.setGlobalRequestsPerMinute(4);
        RateLimitService s = new RateLimitService(p);

        assertThat(s.admitChat("ip1", "u1").allowed()).isTrue();
        assertThat(s.admitChat("ip1", "u1").allowed()).isTrue();
        // u1 is out; the rejection is refunded to ip1 and never reaches the global bucket
        assertThat(s.admitChat("ip1", "u1").rejectedBy()).isEqualTo(RateLimitService.Scope.PER_USER);
        assertThat(s.admitChat("ip1", "u2").allowed()).isTrue();                       // ip1: 3 of 3 used
        assertThat(s.admitChat("ip1", "u3").rejectedBy()).isEqualTo(RateLimitService.Scope.PER_IP);
        assertThat(s.admitChat("ip2", "u3").allowed()).isTrue();                       // global: 4 of 4 used
        RateLimitService.Admission g = s.admitChat("ip3", "u4");
        assertThat(g.rejectedBy()).isEqualTo(RateLimitService.Scope.GLOBAL);
        assertThat(g.retryAfterSeconds()).isBetween(1L, 60L);
        // each layer is configured separately: 0 disables one without touching the others
        p.setGlobalRequestsPerMinute(0);
        RateLimitService noGlobal = new RateLimitService(p);
        for (int i = 0; i < 2; i++) {
            assertThat(noGlobal.admitChat("ip" + i, "u" + i).allowed()).isTrue();
        }
        assertThat(noGlobal.admitChat("ip9", "u0").allowed()).isTrue();
        assertThat(noGlobal.admitChat("ip8", "u0").rejectedBy()).isEqualTo(RateLimitService.Scope.PER_USER);
    }

    @Test
    void refundsKeepARejectedRequestFromUsingUpTheOtherLayers() {
        RateLimitProperties p = new RateLimitProperties();
        p.setRequestsPerMinute(1);
        p.setIpRequestsPerMinute(2);
        p.setGlobalRequestsPerMinute(1000);
        RateLimitService s = new RateLimitService(p);
        assertThat(s.admitChat("ip", "a").allowed()).isTrue();
        for (int i = 0; i < 5; i++) {   // user "a" hammering: each rejection is refunded to the IP bucket
            assertThat(s.admitChat("ip", "a").rejectedBy()).isEqualTo(RateLimitService.Scope.PER_USER);
        }
        assertThat(s.admitChat("ip", "b").allowed()).isTrue();   // the address still has its second request
    }

    @Test
    void loginAndSignupArePerIpLimited() throws Exception {
        limits(1000, 1000, 1000, 2);
        String body = json.writeValueAsString(Map.of("email", "nobody-" + UUID.randomUUID() + "@example.test", "password", "wrong-password"));
        for (int i = 0; i < 2; i++) {
            assertThat(perform(post("/api/auth/login").with(from("10.5.0.1")).contentType(MediaType.APPLICATION_JSON).content(body))
                    .getResponse().getStatus()).isEqualTo(401);
        }
        MockHttpServletResponse limited = perform(post("/api/auth/signup").with(from("10.5.0.1"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("email", "new-" + UUID.randomUUID() + "@example.test", "password", TEST_PASSWORD))))
                .getResponse();
        assertRejected(limited, "AUTH_PER_IP");
        assertThat(perform(post("/api/auth/login").with(from("10.5.0.2")).contentType(MediaType.APPLICATION_JSON).content(body))
                .getResponse().getStatus()).isEqualTo(401);   // other addresses unaffected
    }

    @Test
    void aClientSuppliedForwardedForHeaderDoesNotChangeTheAddress() throws Exception {
        // Without a trusted proxy in front (no RemoteIpValve here), X-Forwarded-For is just a header: the limit
        // follows the connection address, so rotating the header does not give a fresh bucket.
        limits(1000, 2, 1000, 1000);
        for (int i = 0; i < 2; i++) {
            assertThat(perform(post("/api/chat").with(as(newUser())).with(from("10.6.0.1")).header("X-Forwarded-For", "203.0.113." + i)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("message", Q))))
                    .getResponse().getStatus()).isEqualTo(200);
        }
        assertRejected(perform(post("/api/chat").with(as(newUser())).with(from("10.6.0.1")).header("X-Forwarded-For", "203.0.113.99")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("message", Q)))).getResponse(), "PER_IP");
    }

    private MockHttpServletResponse chatVia(String remote, String... headers) throws Exception {
        var b = post("/api/chat").with(as(newUser())).with(from(remote)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("message", Q)));
        for (int i = 0; i < headers.length; i += 2) {
            b = b.header(headers[i], headers[i + 1]);
        }
        return perform(b).getResponse();
    }

    @Test
    void behindTheEdgeEachXRealIpIsItsOwnClient() throws Exception {
        // production: every request arrives from an edge address; X-Real-IP carries the client
        props.setClientIpHeader("X-Real-IP");
        limits(1000, 2, 1000, 1000);
        for (int i = 0; i < 2; i++) {
            // the same client through different edge hosts still shares one bucket
            assertThat(chatVia("100.64.7." + i, "X-Real-IP", "203.0.113.10").getStatus()).isEqualTo(200);
        }
        assertRejected(chatVia("100.64.7.9", "X-Real-IP", "203.0.113.10"), "PER_IP");
        // independent clients behind the same edge address are not limited together
        assertThat(chatVia("100.64.7.0", "X-Real-IP", "203.0.113.11").getStatus()).isEqualTo(200);
        assertThat(chatVia("100.64.7.0", "X-Real-IP", "2001:db8::11").getStatus()).isEqualTo(200);
        // another spelling of the same address is the same client
        assertRejected(chatVia("100.64.7.0", "X-Real-IP", "::ffff:203.0.113.10"), "PER_IP");
    }

    @Test
    void spoofedForwardedForDoesNotChangeTheXRealIpKey() throws Exception {
        props.setClientIpHeader("X-Real-IP");
        limits(1000, 2, 1000, 1000);
        for (int i = 0; i < 2; i++) {
            assertThat(chatVia("100.64.8.1", "X-Real-IP", "203.0.113.20", "X-Forwarded-For", "198.51.100." + i)
                    .getStatus()).isEqualTo(200);
        }
        assertRejected(chatVia("100.64.8.1", "X-Real-IP", "203.0.113.20", "X-Forwarded-For", "198.51.100.99"), "PER_IP");
    }

    @Test
    void absentOrMalformedXRealIpFallsBackToTheConnectionAddressAndCannotBypassTheLimit() throws Exception {
        props.setClientIpHeader("X-Real-IP");
        limits(1000, 3, 1000, 1000);
        assertThat(chatVia("100.64.9.1").getStatus()).isEqualTo(200);                                   // absent
        assertThat(chatVia("100.64.9.1", "X-Real-IP", "not-an-ip").getStatus()).isEqualTo(200);         // garbage
        assertThat(chatVia("100.64.9.1", "X-Real-IP", "203.0.113.30, 203.0.113.31").getStatus()).isEqualTo(200); // list
        // a fourth new malformed value is still the same (connection-address) bucket
        assertRejected(chatVia("100.64.9.1", "X-Real-IP", "evil.example"), "PER_IP");
        assertRejected(chatVia("100.64.9.1", "X-Real-IP", "203.0.113.30", "X-Real-IP", "203.0.113.31"), "PER_IP"); // repeated
        // a valid value is a different client
        assertThat(chatVia("100.64.9.1", "X-Real-IP", "203.0.113.30").getStatus()).isEqualTo(200);
    }

    /** Runs 32 threads x 40 attempts of {@code attempt(thread, i)} at once; returns how many were admitted. */
    private static int concurrently(java.util.function.BiFunction<Integer, Integer, Boolean> attempt) throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(32);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger admitted = new AtomicInteger();
        java.util.List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
        try {
            for (int t = 0; t < 32; t++) {
                int thread = t;
                fs.add(pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < 40; i++) {
                        if (attempt.apply(thread, i)) {
                            admitted.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            go.countDown();
            for (var f : fs) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        return admitted.get();
    }

    @Test
    void limitsAreExactUnderConcurrentAccess() throws Exception {
        RateLimitProperties p = new RateLimitProperties();
        p.setRequestsPerMinute(50);
        p.setIpRequestsPerMinute(80);
        p.setGlobalRequestsPerMinute(1000);
        RateLimitService s = new RateLimitService(p);
        // 1,280 simultaneous attempts by one user from one address: exactly the user's 50 are admitted
        assertThat(concurrently((t, i) -> s.admitChat("hot-ip", "hot-user").allowed())).isEqualTo(50);
        // and the 1,230 rejections were refunded to the address: it was charged exactly 50 of its 80
        assertThat(concurrently((t, i) -> s.admitChat("hot-ip", "other-" + t + "-" + i).allowed())).isEqualTo(30);

        // many users on 4 addresses (4 x 80 = 320 allowed by IP): the global bucket admits exactly 100
        RateLimitProperties g = new RateLimitProperties();
        g.setRequestsPerMinute(50);
        g.setIpRequestsPerMinute(80);
        g.setGlobalRequestsPerMinute(100);
        RateLimitService sg = new RateLimitService(g);
        assertThat(concurrently((t, i) -> sg.admitChat("ip-" + (i % 4), "u-" + t + "-" + i).allowed())).isEqualTo(100);
        // the global bucket stays exhausted afterwards: the 1,180 rejections did not leak tokens back into it
        assertThat(sg.admitChat("ip-0", "late").rejectedBy()).isEqualTo(RateLimitService.Scope.GLOBAL);
    }

    @Test
    void bucketStorageIsBounded() {
        KeyedRateLimiter limiter = new KeyedRateLimiter("test", 5, Duration.ofMinutes(1), 3);
        for (String k : new String[] {"a", "b", "c"}) {
            assertThat(limiter.tryConsume(k).allowed()).isTrue();
        }
        // full of active keys: a new key fails closed instead of growing the map; known keys keep working
        assertThat(limiter.tryConsume("d").allowed()).isFalse();
        assertThat(limiter.trackedKeys()).isEqualTo(3);
        assertThat(limiter.tryConsume("a").allowed()).isTrue();

        // idle keys are evicted (a bucket idle for a whole period is full again, so forgetting it changes nothing)
        KeyedRateLimiter quick = new KeyedRateLimiter("quick", 5, Duration.ofMillis(1), 3);
        quick.tryConsume("a");
        quick.tryConsume("b");
        quick.tryConsume("c");
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(quick.tryConsume("d").allowed()).isTrue();
        assertThat(quick.trackedKeys()).isEqualTo(1);
    }
}
