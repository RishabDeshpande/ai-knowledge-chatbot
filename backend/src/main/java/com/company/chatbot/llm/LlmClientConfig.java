package com.company.chatbot.llm;

import com.company.chatbot.config.AiProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Locale;

/** Selects the LLM provider from {@code ai.provider}. No silent fallback between providers. */
@Configuration
public class LlmClientConfig {

    private static final Logger log = LoggerFactory.getLogger(LlmClientConfig.class);

    @Bean
    public LlmClient llmClient(AiProperties properties) {
        String provider = properties.getProvider() == null ? "" : properties.getProvider().toLowerCase(Locale.ROOT).strip();
        LlmClient client = switch (provider) {
            case "groq" -> new GroqChatClient(properties);
            case "local" -> new LocalExtractiveClient();
            default -> throw new IllegalStateException("Unsupported ai.provider '" + provider + "'. Use 'groq' or 'local'.");
        };
        if (client.configurationProblem() != null) {
            log.warn("LLM provider '{}' is not ready: {}", provider, client.configurationProblem());
        } else {
            log.info("LLM provider '{}' configured (model {})", provider,
                    client instanceof LocalExtractiveClient ? LocalExtractiveClient.MODEL : properties.getModel());
        }
        return client;
    }
}
