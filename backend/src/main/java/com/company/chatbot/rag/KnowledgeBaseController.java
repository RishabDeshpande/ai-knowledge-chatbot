package com.company.chatbot.rag;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.web.AdminGuard;
import com.company.chatbot.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/knowledge-base")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBase;
    private final RetrievalService retrieval;
    private final QueryProcessor queryProcessor;
    private final VectorStore vectorStore;
    private final AiProperties properties;
    private final AdminGuard adminGuard;

    public KnowledgeBaseController(KnowledgeBaseService knowledgeBase, RetrievalService retrieval, QueryProcessor queryProcessor,
                                   VectorStore vectorStore, AiProperties properties, AdminGuard adminGuard) {
        this.knowledgeBase = knowledgeBase;
        this.retrieval = retrieval;
        this.queryProcessor = queryProcessor;
        this.vectorStore = vectorStore;
        this.properties = properties;
        this.adminGuard = adminGuard;
    }

    public record ChunkDto(String id, String section, String content, int tokens) { }

    @GetMapping
    public Map<String, Object> overview() {
        return Map.of(
                "documents", knowledgeBase.documents(),
                "totalChunks", vectorStore.size(),
                "embeddingModel", knowledgeBase.embeddingModel(),
                "lastIndexedAt", String.valueOf(knowledgeBase.lastIndexedAt()));
    }

    @GetMapping("/chunks")
    public List<ChunkDto> chunks(@RequestParam String source) {
        return vectorStore.all().stream().filter(c -> c.sourceFile().equals(source))
                .map(c -> new ChunkDto(c.id(), c.section(), c.content(), c.tokenCount())).toList();
    }

    public record SearchHit(String source, String section, String content, double score, boolean selected) { }

    /** Retrieval debugging: shows raw similarity scores and which chunks pass the optimized filters. */
    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam("q") String q) {
        if (q == null || q.isBlank() || q.length() > 2000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "q must be 1-2000 characters");
        }
        String cleaned = queryProcessor.cleanup(q);
        PipelineSettings settings = PipelineSettings.of(PipelineMode.OPTIMIZED, properties);
        RetrievalResult r = retrieval.retrieve(cleaned, settings);
        List<SearchHit> hits = r.candidates().stream().map(sc -> new SearchHit(sc.chunk().sourceFile(), sc.chunk().section(),
                sc.chunk().content(), Math.round(sc.score() * 1000) / 1000.0, r.selected().contains(sc))).toList();
        return Map.of("query", cleaned, "minSimilarity", properties.getRetrieval().getMinSimilarity(),
                "topK", settings.topK(), "hits", hits);
    }

    @PostMapping("/reindex")
    public KnowledgeBaseService.IngestionReport reindex(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        adminGuard.check(token);
        return knowledgeBase.ingest(true);
    }
}
