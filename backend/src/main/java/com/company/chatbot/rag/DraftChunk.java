package com.company.chatbot.rag;

/** A chunk produced by the chunker, before embedding. */
public record DraftChunk(String sourceFile, String documentTitle, String section, int index, String content, int tokenCount) {

    /** Text that is embedded: the title and section make short clauses easier to match. */
    public String embeddingText() {
        return documentTitle + ". " + (section == null ? "" : section + ": ") + content;
    }
}
