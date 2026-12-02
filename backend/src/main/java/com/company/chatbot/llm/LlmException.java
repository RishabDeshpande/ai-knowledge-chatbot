package com.company.chatbot.llm;

public class LlmException extends RuntimeException {

    private final boolean configurationError;

    public LlmException(String message, boolean configurationError) {
        super(message);
        this.configurationError = configurationError;
    }

    private int providerStatus;

    public LlmException(String message, Throwable cause) {
        super(message, cause);
        this.configurationError = false;
    }

    private Integer retryAfterSeconds;

    public LlmException(String message, Throwable cause, int providerStatus) {
        this(message, cause);
        this.providerStatus = providerStatus;
    }

    public LlmException(String message, Throwable cause, int providerStatus, Integer retryAfterSeconds) {
        this(message, cause, providerStatus);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** Provider's Retry-After in seconds, if it sent one. */
    public Integer getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    /** HTTP status returned by the provider, 0 if none (network error, timeout, parsing). */
    public int getProviderStatus() {
        return providerStatus;
    }

    public boolean isConfigurationError() {
        return configurationError;
    }
}
