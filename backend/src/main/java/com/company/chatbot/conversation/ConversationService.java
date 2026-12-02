package com.company.chatbot.conversation;

import com.company.chatbot.web.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class ConversationService {

    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;

    public ConversationService(ConversationRepository conversations, ChatMessageRepository messages) {
        this.conversations = conversations;
        this.messages = messages;
    }

    @Transactional
    public Conversation create(String userId, String title) {
        String t = (title == null || title.isBlank()) ? "New conversation" : abbreviate(title.strip(), 60);
        return conversations.save(new Conversation(UUID.randomUUID().toString(), userId, t));
    }

    public List<Conversation> list(String userId) {
        return conversations.findByUserIdOrderByUpdatedAtDesc(userId);
    }

    /** Conversations are only visible to the user that owns them; others get 404. */
    public Conversation get(String id, String userId) {
        return conversations.findByIdAndUserId(id, userId).orElseThrow(() -> ApiException.notFound("Conversation"));
    }

    public List<ChatMessage> messages(String conversationId) {
        return messages.findByConversationIdOrderByIdAsc(conversationId);
    }

    public long messageCount(String conversationId) {
        return messages.countByConversationId(conversationId);
    }

    @Transactional
    public void delete(String id, String userId) {
        Conversation c = get(id, userId);
        messages.deleteByConversationId(c.getId());
        conversations.delete(c);
    }

    /** Removes all messages and the memory summary, keeping the conversation itself. */
    @Transactional
    public Conversation clear(String id, String userId) {
        Conversation c = get(id, userId);
        messages.deleteByConversationId(c.getId());
        c.setSummary(null);
        c.setTitle("New conversation");
        c.touch();
        return conversations.save(c);
    }

    @Transactional
    public void saveExchange(Conversation c, ChatMessage user, ChatMessage assistant, String summary) {
        messages.save(user);
        messages.save(assistant);
        if ("New conversation".equals(c.getTitle())) {
            c.setTitle(abbreviate(user.getContent(), 60));
        }
        c.setSummary(summary);
        c.touch();
        conversations.save(c);
    }

    static String abbreviate(String s, int max) {
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() <= max ? one : one.substring(0, max - 1).strip() + "…";
    }
}
