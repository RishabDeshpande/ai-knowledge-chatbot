package com.company.chatbot.llm;

import com.company.chatbot.config.AiProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Admission control for LLM calls: bounded concurrency and a bounded wait queue, without blocking any thread.
 * <ul>
 *   <li>At most {@code max-concurrent-calls} provider calls are in flight.</li>
 *   <li>Further calls wait in a FIFO queue of at most {@code max-queued-calls} entries; the queue holds only small
 *       records (no thread waits). An entry that waited {@code queue-timeout-seconds} fails with
 *       {@link LlmOverloadedException} and is never sent.</li>
 *   <li>When the queue is full, the call fails at once with {@link LlmOverloadedException} (HTTP 503 with
 *       Retry-After), instead of piling up work.</li>
 * </ul>
 * Every submitted request reaches the provider at most once from here (the Groq client retries a 429 once by itself).
 */
@Component
public class LlmDispatcher {

    private static final Logger log = LoggerFactory.getLogger(LlmDispatcher.class);

    /** Counters for tests, diagnostics and the benchmark. */
    public record Stats(int inFlight, int queued, long started, long rejected, long expired, int maxConcurrent, int maxQueued) { }

    private final class Pending {
        final LlmRequest request;
        final CompletableFuture<LlmResponse> future = new CompletableFuture<>();
        java.util.concurrent.ScheduledFuture<?> timeout;

        Pending(LlmRequest request) {
            this.request = request;
        }
    }

    private final LlmClient client;
    private final int maxConcurrent;
    private final int maxQueued;
    private final long queueTimeoutSeconds;
    private final Deque<Pending> queue = new ArrayDeque<>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor timer;
    private int inFlight;   // guarded by this
    private final AtomicLong started = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong expired = new AtomicLong();

    public LlmDispatcher(LlmClient client, AiProperties properties) {
        this.client = client;
        AiProperties.Concurrency c = properties.getConcurrency();
        this.maxConcurrent = Math.max(1, c.getMaxConcurrentCalls());
        this.maxQueued = Math.max(0, c.getMaxQueuedCalls());
        this.queueTimeoutSeconds = Math.max(1, c.getQueueTimeoutSeconds());
        this.timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "llm-queue-timer");
            t.setDaemon(true);
            return t;
        });
        this.timer.setRemoveOnCancelPolicy(true);   // a started call's timeout task is dropped at once
    }

    /** Never throws: an overload or a provider error completes the returned future exceptionally. */
    public CompletableFuture<LlmResponse> submit(LlmRequest request) {
        Pending p = new Pending(request);
        synchronized (this) {
            if (inFlight >= maxConcurrent) {
                if (queue.size() >= maxQueued) {
                    rejected.incrementAndGet();
                    return CompletableFuture.failedFuture(new LlmOverloadedException(
                            "The assistant is handling too many requests right now. Please try again in a few seconds.",
                            Math.min(queueTimeoutSeconds, 10)));
                }
                queue.addLast(p);
                p.timeout = timer.schedule(() -> expire(p), queueTimeoutSeconds, TimeUnit.SECONDS);
                return p.future;
            }
            inFlight++;
        }
        start(p);
        return p.future;
    }

    private void expire(Pending p) {
        boolean removed;
        synchronized (this) {
            removed = queue.remove(p);
        }
        if (removed) {
            expired.incrementAndGet();
            p.future.completeExceptionally(new LlmOverloadedException(
                    "The assistant is busy: the request waited " + queueTimeoutSeconds + " s without a free slot. Please try again.",
                    5));
        }
    }

    private void start(Pending p) {
        started.incrementAndGet();
        CompletableFuture<LlmResponse> call;
        try {
            call = client.completeAsync(p.request);
        } catch (RuntimeException e) {   // defensive: completeAsync must not throw
            call = CompletableFuture.failedFuture(e);
        }
        call.whenComplete((response, error) -> {
            try {
                if (error != null) {
                    p.future.completeExceptionally(error instanceof CompletionException && error.getCause() != null
                            ? error.getCause() : error);
                } else {
                    p.future.complete(response);
                }
            } finally {
                releaseSlot();
            }
        });
    }

    private void releaseSlot() {
        Pending next;
        synchronized (this) {
            next = queue.pollFirst();
            while (next != null && next.future.isDone()) {   // cancelled by its caller while waiting
                next = queue.pollFirst();
            }
            if (next == null) {
                inFlight--;
            }
        }
        if (next != null) {
            if (next.timeout != null) {
                next.timeout.cancel(false);
            }
            start(next);   // the slot passes directly to the oldest waiting call
        }
    }

    public synchronized Stats stats() {
        return new Stats(inFlight, queue.size(), started.get(), rejected.get(), expired.get(), maxConcurrent, maxQueued);
    }

    @PreDestroy
    void shutdown() {
        timer.shutdownNow();
        log.debug("LLM dispatcher stopped: {}", stats());
    }
}
