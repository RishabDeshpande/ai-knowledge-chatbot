package com.company.chatbot.config;

/**
 * BASELINE sends a large, unfiltered amount of context and the full conversation history.
 * OPTIMIZED applies similarity filtering, deduplication, context/history token budgets and output limits.
 */
public enum PipelineMode {
    BASELINE,
    OPTIMIZED
}
