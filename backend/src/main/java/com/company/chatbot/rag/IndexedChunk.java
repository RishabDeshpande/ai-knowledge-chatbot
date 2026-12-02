package com.company.chatbot.rag;

import java.util.Set;

/** In-memory representation of a chunk in the vector index (normalised vector + lexical fingerprint). */
public record IndexedChunk(String id, String sourceFile, String documentTitle, String section, int chunkIndex,
                           String content, int tokenCount, float[] vector, Set<String> words) {

    /** Compact form placed in the LLM prompt. */
    public String promptText() {
        return section == null ? content : section + ": " + content;
    }
}
