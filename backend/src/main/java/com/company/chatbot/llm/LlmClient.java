package com.company.chatbot.llm;

public interface LlmClient {

    LlmResponse complete(LlmRequest request);

    /** Provider id, e.g. "groq" or "local". */
    String provider();

    /** Null when ready; otherwise a human-readable description of the missing configuration. */
    String configurationProblem();

    /** The model name actually used: the configured one, unless the provider has a fixed model. */
    default String effectiveModel(String configuredModel) {
        return configuredModel;
    }
}
