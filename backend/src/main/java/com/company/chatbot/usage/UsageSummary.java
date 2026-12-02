package com.company.chatbot.usage;

import java.util.List;
import java.util.Map;

/** Response of GET /api/usage. Every number is aggregated from persisted usage records. */
public record UsageSummary(
        String scope,
        long requests,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        double estimatedCost,
        String currency,
        Map<String, Long> requestsByStatus,
        Averages averages,
        Breakdown breakdown,
        List<Group> byModel,
        List<Group> byMode,
        List<Daily> daily,
        List<ConversationUsage> topConversations,
        long actualUsageRequests,
        long estimatedUsageRequests) {

    /** Averages over requests that reached the LLM (status SUCCESS). */
    public record Averages(double inputTokensPerRequest, double outputTokensPerRequest, double totalTokensPerRequest,
                           double costPerRequest, double contextTokensPerRequest, double historyTokensPerRequest,
                           double latencyMs) { }

    /** Where the input tokens go (local tokenizer estimate of the prompt parts) plus output. */
    public record Breakdown(long systemPromptTokens, long questionTokens, long historyTokens, long contextTokens,
                            long outputTokens) { }

    public record Group(String key, long requests, long inputTokens, long outputTokens, long totalTokens, double estimatedCost) { }

    public record Daily(String date, long requests, long blocked, long inputTokens, long outputTokens, long totalTokens,
                        double estimatedCost) { }

    public record ConversationUsage(String conversationId, String title, long requests, long totalTokens, double estimatedCost) { }
}
