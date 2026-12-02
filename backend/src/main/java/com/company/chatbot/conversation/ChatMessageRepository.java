package com.company.chatbot.conversation;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    List<ChatMessage> findByConversationIdOrderByIdAsc(String conversationId);

    long countByConversationId(String conversationId);

    void deleteByConversationId(String conversationId);
}
