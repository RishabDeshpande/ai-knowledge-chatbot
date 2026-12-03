package com.company.chatbot.llm;

import java.util.concurrent.CompletableFuture;

public interface LlmClient {

    /** Blocking call. Used by callers that run on their own background thread (evaluation, experiment). */
    LlmResponse complete(LlmRequest request);

    /**
     * Non-blocking call: returns at once and completes when the provider has answered. The default runs
     * {@link #complete} on the caller's thread, which is right for providers that answer in-process
     * (the offline extractive answerer). Remote providers override it with non-blocking I/O.
     * Failures complete the future exceptionally (with an {@link LlmException}); this method never throws.
     */
    default CompletableFuture<LlmResponse> completeAsync(LlmRequest request) {
        try {
            return CompletableFuture.completedFuture(complete(request));
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Provider id, e.g. "groq" or "local". */
    String provider();

    /** Null when ready; otherwise a human-readable description of the missing configuration. */
    String configurationProblem();

    /** The model name actually used: the configured one, unless the provider has a fixed model. */
    default String effectiveModel(String configuredModel) {
        return configuredModel;
    }
}
