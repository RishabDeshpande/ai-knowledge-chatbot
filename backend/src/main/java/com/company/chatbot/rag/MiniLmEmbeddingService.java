package com.company.chatbot.rag;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Sentence embeddings with all-MiniLM-L6-v2 (384 dimensions) running in-process via ONNX Runtime.
 * No API key or network call is needed, and embedding the knowledge base costs no LLM tokens.
 */
@Service
public class MiniLmEmbeddingService implements EmbeddingService {

    private final EmbeddingModel model = new AllMiniLmL6V2EmbeddingModel();

    @Override
    public float[] embed(String text) {
        return model.embed(text).content().vector();
    }

    @Override
    public List<float[]> embedAll(List<String> texts) {
        List<TextSegment> segments = texts.stream().map(TextSegment::from).toList();
        return model.embedAll(segments).content().stream().map(Embedding::vector).toList();
    }

    @Override
    public String modelName() {
        return "all-MiniLM-L6-v2";
    }
}
