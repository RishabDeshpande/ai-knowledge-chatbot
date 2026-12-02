package com.company.chatbot.usage;

public enum UsageSource {
    /** Token counts reported by the provider in its response. */
    ACTUAL,
    /** Counted locally with the configured tokenizer (provider did not report usage). */
    ESTIMATED,
    /** No tokens were consumed. */
    NONE
}
