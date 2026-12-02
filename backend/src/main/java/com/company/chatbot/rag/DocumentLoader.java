package com.company.chatbot.rag;

import com.company.chatbot.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/** Loads .txt/.md policy documents from the configured classpath or file-system location. */
@Component
public class DocumentLoader {

    private static final Logger log = LoggerFactory.getLogger(DocumentLoader.class);

    private final AppProperties properties;
    private final TextCleaner cleaner;
    private final PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

    public DocumentLoader(AppProperties properties, TextCleaner cleaner) {
        this.properties = properties;
        this.cleaner = cleaner;
    }

    public List<SourceDocument> loadAll() {
        String base = properties.getKnowledgeBase().getLocation();
        if (!base.startsWith("classpath:") && !base.startsWith("file:")) {
            base = "file:" + base;
        }
        if (!base.endsWith("/")) {
            base = base + "/";
        }
        List<SourceDocument> docs = new ArrayList<>();
        try {
            List<Resource> resources = new ArrayList<>();
            resources.addAll(List.of(resolver.getResources(base + "*.txt")));
            resources.addAll(List.of(resolver.getResources(base + "*.md")));
            resources.sort(Comparator.comparing(r -> String.valueOf(r.getFilename())));
            for (Resource r : resources) {
                String name = r.getFilename();
                if (name == null || properties.getKnowledgeBase().getExclude().contains(name)) {
                    continue;
                }
                byte[] bytes = r.getInputStream().readAllBytes();
                String raw = new String(bytes, StandardCharsets.UTF_8);
                String cleaned = cleaner.clean(raw);
                if (cleaned.isBlank()) {
                    log.warn("Skipping empty knowledge-base document {}", name);
                    continue;
                }
                String title = cleaned.lines().findFirst().orElse(name).strip();
                docs.add(new SourceDocument(name, title, cleaned, sha256(bytes)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load knowledge base from " + base, e);
        }
        log.info("Loaded {} knowledge-base documents from {}", docs.size(), base);
        return docs;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
