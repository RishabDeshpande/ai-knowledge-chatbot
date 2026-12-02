package com.company.chatbot.llm;

/**
 * Provider reply. Token fields are null when the provider does not report usage; the caller then falls back
 * to local tokenizer estimates and marks the usage as ESTIMATED.
 */
public record LlmResponse(String content, Integer inputTokens, Integer outputTokens, Integer totalTokens,
                          String model, String providerRequestId, String finishReason, Integer reasoningTokens) {

    public LlmResponse(String content, Integer inputTokens, Integer outputTokens, Integer totalTokens,
                       String model, String providerRequestId, String finishReason) {
        this(content, inputTokens, outputTokens, totalTokens, model, providerRequestId, finishReason, null);
    }

    public boolean hasUsage() {
        return inputTokens != null && outputTokens != null;
    }
}
