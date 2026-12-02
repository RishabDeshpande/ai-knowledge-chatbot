package com.company.chatbot.rag;

/** A loaded and cleaned knowledge-base document. */
public record SourceDocument(String fileName, String title, String text, String fileHash) { }
