package com.company.chatbot.chat;

import com.company.chatbot.verification.AnswerVerification;

import java.util.List;

public record ChatResponse(
        String conversationId,
        String requestId,
        String answer,
        List<String> sources,
        /** ANSWERED, NOT_FOUND or BUDGET_EXCEEDED */
        String status,
        Usage usage,
        List<Citation> citations,
        Retrieval retrieval,
        Memory memory,
        Budget budget,
        String mode,
        String provider,
        String model,
        long latencyMs,
        String timestamp,
        /** Claim-level check of the answer against the prompt evidence; null when not applicable or disabled. */
        AnswerVerification verification) {

    public ChatResponse(String conversationId, String requestId, String answer, List<String> sources, String status,
                        Usage usage, List<Citation> citations, Retrieval retrieval, Memory memory, Budget budget,
                        String mode, String provider, String model, long latencyMs, String timestamp) {
        this(conversationId, requestId, answer, sources, status, usage, citations, retrieval, memory, budget, mode,
                provider, model, latencyMs, timestamp, null);
    }

    /**
     * @param usageSource ACTUAL (reported by provider), ESTIMATED (local tokenizer) or NONE (LLM not called)
     * @param breakdown   local-tokenizer estimate of where the input tokens were spent
     */
    public record Usage(int inputTokens, int outputTokens, int totalTokens, double estimatedCost, String currency,
                        String usageSource, Breakdown breakdown, int maxOutputTokens, Integer reasoningTokens) {

        public Usage(int inputTokens, int outputTokens, int totalTokens, double estimatedCost, String currency,
                     String usageSource, Breakdown breakdown, int maxOutputTokens) {
            this(inputTokens, outputTokens, totalTokens, estimatedCost, currency, usageSource, breakdown, maxOutputTokens, null);
        }
    }

    public record Breakdown(int systemPromptTokens, int questionTokens, int historyTokens, int contextTokens,
                            int estimatedInputTokens) { }

    public record Citation(String source, String section, double score, String excerpt) { }

    public record Retrieval(String query, int candidates, int belowThreshold, int duplicatesRemoved,
                            int droppedOverChunkCap, int droppedForTokenBudget, int chunksUsed, double bestScore) { }

    public record Memory(int totalMessages, int recentMessagesUsed, int summarizedMessages, int droppedMessages,
                         boolean summaryUsed) { }

    public record Budget(long tokensUsedToday, long maxDailyTokens, double costUsedToday, double maxDailyCost,
                         String currency, String resetsAt) { }
}
