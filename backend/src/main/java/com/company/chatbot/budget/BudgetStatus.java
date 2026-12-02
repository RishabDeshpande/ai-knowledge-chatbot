package com.company.chatbot.budget;

public record BudgetStatus(String userId, long tokensUsedToday, long maxDailyTokens, double costUsedToday,
                           double maxDailyCost, String currency, String resetsAt) {

    public long remainingTokens() {
        return Math.max(0, maxDailyTokens - tokensUsedToday);
    }

    public double remainingCost() {
        return Math.max(0, maxDailyCost - costUsedToday);
    }
}
