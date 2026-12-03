package com.company.chatbot.memory;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.conversation.ChatMessage;
import com.company.chatbot.conversation.MessageRole;
import com.company.chatbot.llm.LlmMessage;
import com.company.chatbot.token.TokenCounter;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Conversation memory strategy (optimized mode):
 * <ol>
 *   <li>Keep the last {@code recent-exchanges} user/assistant exchanges verbatim.</li>
 *   <li>Condense older messages into a rolling extractive summary ("Q: ... -> A: first sentence"), capped at
 *       {@code summary-max-tokens}. It costs no extra LLM call.</li>
 *   <li>Enforce {@code max-history-tokens}: drop the oldest verbatim messages first, then shrink the summary.</li>
 * </ol>
 * Baseline mode replays the entire conversation verbatim.
 */
@Service
public class ConversationMemoryService {

    static final String SUMMARY_PREFIX = "Summary of the earlier conversation (context only, not a knowledge source):\n";

    private final TokenCounter tokens;
    private final AiProperties properties;

    public ConversationMemoryService(TokenCounter tokens, AiProperties properties) {
        this.tokens = tokens;
        this.properties = properties;
    }

    public MemoryContext buildFull(List<ChatMessage> history) {
        List<ChatMessage> dialogue = dialogue(history);
        List<LlmMessage> msgs = dialogue.stream().map(ConversationMemoryService::toLlm).toList();
        int t = msgs.stream().mapToInt(m -> tokens.countMessage(m.content())).sum();
        return new MemoryContext(msgs, null, t, msgs.size(), 0, 0, dialogue.size());
    }

    public MemoryContext buildWindowed(List<ChatMessage> history, int historyTokenBudget) {
        List<ChatMessage> dialogue = dialogue(history);
        if (dialogue.isEmpty() || historyTokenBudget <= 0) {
            return new MemoryContext(List.of(), null, 0, 0, 0, dialogue.size(), dialogue.size());
        }
        int windowSize = Math.max(0, properties.getMemory().getRecentExchanges() * 2);
        int split = Math.max(0, dialogue.size() - windowSize);
        List<ChatMessage> older = dialogue.subList(0, split);
        List<ChatMessage> recent = new ArrayList<>(dialogue.subList(split, dialogue.size()));

        List<String> summaryLines = summarise(older);
        int dropped = 0;

        // 1. drop oldest verbatim messages until the window (plus a minimal summary) fits
        while (!recent.isEmpty() && cost(summaryLines, recent) > historyTokenBudget) {
            ChatMessage removed = recent.remove(0);
            dropped++;
            // keep exchanges aligned: never start the window with an orphan assistant reply
            if (removed.getRole() == MessageRole.USER && !recent.isEmpty() && recent.get(0).getRole() == MessageRole.ASSISTANT) {
                recent.remove(0);
                dropped++;
            }
        }
        // 2. shrink summary (drop oldest lines) until it fits
        while (!summaryLines.isEmpty() && cost(summaryLines, recent) > historyTokenBudget) {
            summaryLines.remove(0);
        }

        List<LlmMessage> msgs = new ArrayList<>();
        String summary = summaryLines.isEmpty() ? null : String.join("\n", summaryLines);
        if (summary != null) {
            msgs.add(LlmMessage.system(SUMMARY_PREFIX + summary));
        }
        recent.forEach(m -> msgs.add(toLlm(m)));
        int t = msgs.stream().mapToInt(m -> tokens.countMessage(m.content())).sum();
        return new MemoryContext(List.copyOf(msgs), summary, t, recent.size(), older.size(), dropped, dialogue.size());
    }

    /** One line per older exchange, newest last, capped at summary-max-tokens. */
    List<String> summarise(List<ChatMessage> older) {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < older.size(); i++) {
            ChatMessage m = older.get(i);
            if (m.getRole() != MessageRole.USER) {
                continue;
            }
            String q = tokens.truncate(oneLine(m.getContent()), 30);
            String a = "";
            if (i + 1 < older.size() && older.get(i + 1).getRole() == MessageRole.ASSISTANT) {
                a = tokens.truncate(firstSentence(oneLine(older.get(i + 1).dialogueContent())), 40);
            }
            lines.add("- Q: " + q + (a.isEmpty() ? "" : " -> A: " + a));
        }
        int max = properties.getMemory().getSummaryMaxTokens();
        while (!lines.isEmpty() && tokens.count(String.join("\n", lines)) > max) {
            lines.remove(0);
        }
        return lines;
    }

    private int cost(List<String> summaryLines, List<ChatMessage> recent) {
        int t = summaryLines.isEmpty() ? 0 : tokens.countMessage(SUMMARY_PREFIX + String.join("\n", summaryLines));
        for (ChatMessage m : recent) {
            t += tokens.countMessage(m.dialogueContent());
        }
        return t;
    }

    private static List<ChatMessage> dialogue(List<ChatMessage> history) {
        return history.stream().filter(ChatMessage::isDialogue).toList();
    }

    private static LlmMessage toLlm(ChatMessage m) {
        return m.getRole() == MessageRole.USER ? LlmMessage.user(m.getContent()) : LlmMessage.assistant(m.dialogueContent());
    }

    private static String oneLine(String s) {
        return s.replaceAll("\\s+", " ").strip();
    }

    private static String firstSentence(String s) {
        int idx = s.indexOf(". ");
        return idx > 0 ? s.substring(0, idx + 1) : s;
    }
}
