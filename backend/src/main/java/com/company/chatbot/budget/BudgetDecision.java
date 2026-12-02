package com.company.chatbot.budget;

/**
 * @param allowed          whether the LLM may be called
 * @param reason           DAILY_TOKEN_BUDGET_EXCEEDED / DAILY_COST_BUDGET_EXCEEDED when blocked
 * @param maxOutputTokens  output limit after capping it to the remaining budget
 */
public record BudgetDecision(boolean allowed, String reason, String message, int maxOutputTokens, BudgetStatus status) {
}
