package com.company.chatbot.rag;

/** An indexed chunk together with its similarity to the query. */
public record ScoredChunk(IndexedChunk chunk, double score) { }
