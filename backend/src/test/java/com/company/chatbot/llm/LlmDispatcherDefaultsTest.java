package com.company.chatbot.llm;

import com.company.chatbot.config.AiProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The dispatcher with the shipped defaults (8 in flight, 32 queued, 20 s queue wait), without Spring. */
class LlmDispatcherDefaultsTest {

    final ConcurrentLinkedQueue<CompletableFuture<LlmResponse>> calls = new ConcurrentLinkedQueue<>();
    final AtomicInteger started = new AtomicInteger();
    LlmDispatcher dispatcher;

    LlmClient manual() {
        return new LlmClient() {
            @Override public CompletableFuture<LlmResponse> completeAsync(LlmRequest r) {
                started.incrementAndGet();
                CompletableFuture<LlmResponse> f = new CompletableFuture<>();
                calls.add(f);
                return f;
            }
            @Override public LlmResponse complete(LlmRequest r) { throw new UnsupportedOperationException(); }
            @Override public String provider() { return "manual"; }
            @Override public String configurationProblem() { return null; }
        };
    }

    static LlmResponse ok() {
        return new LlmResponse("a", 1, 1, 2, "m", "manual", "stop");
    }

    @AfterEach
    void stop() {
        if (dispatcher != null) {
            dispatcher.shutdown();
        }
    }

    @Test
    void shippedDefaultsAreEightInFlightAndThirtyTwoQueued() {
        AiProperties props = new AiProperties();
        assertThat(props.getConcurrency().getMaxConcurrentCalls()).isEqualTo(8);
        assertThat(props.getConcurrency().getMaxQueuedCalls()).isEqualTo(32);
        assertThat(props.getConcurrency().getQueueTimeoutSeconds()).isEqualTo(20);
        dispatcher = new LlmDispatcher(manual(), props);

        List<CompletableFuture<LlmResponse>> accepted = new ArrayList<>();
        int rejected = 0;
        for (int i = 0; i < 45; i++) {
            CompletableFuture<LlmResponse> f = dispatcher.submit(null);
            if (f.isCompletedExceptionally()) {
                rejected++;
                assertThatThrownBy(f::join).hasCauseInstanceOf(LlmOverloadedException.class);
            } else {
                accepted.add(f);
            }
        }
        assertThat(started.get()).isEqualTo(8);
        assertThat(dispatcher.stats().queued()).isEqualTo(32);
        assertThat(rejected).isEqualTo(5);

        // failures and successes both free their slot; queued calls start in order, never more than 8 at once
        int failures = 0;
        while (!calls.isEmpty()) {
            CompletableFuture<LlmResponse> f = calls.poll();
            if (failures++ % 2 == 0) {
                f.completeExceptionally(new LlmException("provider failed", false));
            } else {
                f.complete(ok());
            }
            assertThat(dispatcher.stats().inFlight()).isLessThanOrEqualTo(8);
        }
        assertThat(started.get()).isEqualTo(40);   // each accepted request called the provider exactly once
        assertThat(accepted).allMatch(CompletableFuture::isDone);
        LlmDispatcher.Stats s = dispatcher.stats();
        assertThat(s.inFlight()).isZero();
        assertThat(s.queued()).isZero();
        assertThat(s.rejected()).isEqualTo(5);
    }

    @Test
    void queuedCallsExpireAfterTheQueueTimeout() throws Exception {
        AiProperties props = new AiProperties();
        props.getConcurrency().setQueueTimeoutSeconds(1);   // the 20 s default, shortened for the test
        dispatcher = new LlmDispatcher(manual(), props);
        for (int i = 0; i < 8; i++) {
            dispatcher.submit(null);
        }
        CompletableFuture<LlmResponse> waiting = dispatcher.submit(null);
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> waiting.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(LlmOverloadedException.class);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isBetween(500L, 3000L);
        assertThat(dispatcher.stats().queued()).isZero();
        assertThat(dispatcher.stats().expired()).isEqualTo(1);
        // the expired call never reaches the provider, even when a slot frees up later
        calls.poll().complete(ok());
        assertThat(started.get()).isEqualTo(8);
        assertThat(dispatcher.stats().inFlight()).isEqualTo(7);
    }

    @Test
    void aProviderThatThrowsSynchronouslyStillReleasesItsSlot() {
        AiProperties props = new AiProperties();
        props.getConcurrency().setMaxConcurrentCalls(1);
        dispatcher = new LlmDispatcher(new LlmClient() {
            @Override public CompletableFuture<LlmResponse> completeAsync(LlmRequest r) { throw new IllegalStateException("bug"); }
            @Override public LlmResponse complete(LlmRequest r) { throw new IllegalStateException("bug"); }
            @Override public String provider() { return "broken"; }
            @Override public String configurationProblem() { return null; }
        }, props);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> dispatcher.submit(null).join()).isInstanceOf(CompletionException.class);
        }
        assertThat(dispatcher.stats().inFlight()).isZero();
    }
}
