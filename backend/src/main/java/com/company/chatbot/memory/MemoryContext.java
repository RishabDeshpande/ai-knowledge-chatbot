package com.company.chatbot.memory;

import com.company.chatbot.llm.LlmMessage;

import java.util.List;

/**
 * History that will be sent to the LLM.
 *
 * @param messages            summary message (if any) followed by recent messages, oldest first
 * @param summary             rolling summary text of older messages (null if none)
 * @param tokens              estimated tokens of {@code messages}
 * @param recentMessagesUsed  number of verbatim messages included
 * @param summarizedMessages  number of older messages represented by the summary
 * @param droppedMessages     messages removed to respect the history-token budget
 */
public record MemoryContext(List<LlmMessage> messages, String summary, int tokens, int recentMessagesUsed,
                            int summarizedMessages, int droppedMessages, int totalMessages) {

    public boolean trimmed() {
        return droppedMessages > 0;
    }

    public static MemoryContext empty() {
        return new MemoryContext(List.of(), null, 0, 0, 0, 0, 0);
    }
}
