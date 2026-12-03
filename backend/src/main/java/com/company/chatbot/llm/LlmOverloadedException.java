package com.company.chatbot.llm;

/** The LLM call was not started: every slot was busy and the wait queue was full, or the wait took too long. */
public class LlmOverloadedException extends RuntimeException {

    private final long retryAfterSeconds;

    public LlmOverloadedException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
