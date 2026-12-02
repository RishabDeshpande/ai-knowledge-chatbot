package com.company.chatbot.usage;

public enum RequestStatus {
    /** LLM was called and answered (including grounded "not found" answers from the LLM). */
    SUCCESS,
    /** No relevant knowledge-base content was retrieved, so the LLM was not called. */
    NO_CONTEXT,
    /** Daily token/cost budget reached: LLM call blocked. */
    BLOCKED_BUDGET,
    /** Rejected by the per-minute rate limiter (HTTP 429). */
    RATE_LIMITED,
    /** LLM call failed. */
    ERROR
}
