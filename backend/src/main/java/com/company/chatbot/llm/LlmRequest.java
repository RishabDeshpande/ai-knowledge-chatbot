package com.company.chatbot.llm;

import com.company.chatbot.rag.IndexedChunk;

import java.util.List;

/**
 * @param question      the cleaned user question (used by the offline extractive provider)
 * @param contextChunks the chunks included in the prompt (used by the offline extractive provider)
 */
public record LlmRequest(String model, List<LlmMessage> messages, int maxOutputTokens, Double temperature,
                         String question, List<IndexedChunk> contextChunks) { }
