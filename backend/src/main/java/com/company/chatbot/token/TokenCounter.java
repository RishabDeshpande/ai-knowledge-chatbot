package com.company.chatbot.token;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.llm.LlmMessage;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Local BPE token counter (jtokkit). Used to budget prompts BEFORE they are sent. Actual billed usage
 * always comes from the provider response when the provider reports it.
 */
@Component
public class TokenCounter {

    /** Per-message framing overhead used by OpenAI chat formats (role + separators). */
    public static final int TOKENS_PER_MESSAGE = 4;
    /** Tokens that prime the assistant reply. */
    public static final int REPLY_PRIMING_TOKENS = 3;

    private final Encoding encoding;

    public TokenCounter(AiProperties properties) {
        EncodingRegistry registry = Encodings.newLazyEncodingRegistry();
        this.encoding = registry.getEncoding(properties.getTokenizerEncoding())
                .orElseThrow(() -> new IllegalArgumentException("Unknown tokenizer encoding: " + properties.getTokenizerEncoding()));
    }

    public int count(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return encoding.countTokensOrdinary(text);
    }

    /** Tokens of one chat message including framing overhead. */
    public int countMessage(String content) {
        return count(content) + TOKENS_PER_MESSAGE;
    }

    public int countMessages(List<LlmMessage> messages) {
        int total = REPLY_PRIMING_TOKENS;
        for (LlmMessage m : messages) {
            total += countMessage(m.content());
        }
        return total;
    }

    /** Truncates text to at most maxTokens tokens. */
    public String truncate(String text, int maxTokens) {
        if (text == null || maxTokens <= 0) {
            return "";
        }
        if (count(text) <= maxTokens) {
            return text;
        }
        var tokens = encoding.encodeOrdinary(text, maxTokens);
        return encoding.decode(tokens.getTokens());
    }
}
