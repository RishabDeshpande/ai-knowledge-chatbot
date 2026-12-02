package com.company.chatbot.experiment;

import com.company.chatbot.config.AppProperties;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The supplied RAG validation questions plus the answer key used to grade answers. */
@Component
public class ValidationSet {

    private static final Pattern QUESTION = Pattern.compile("^(\\d+)\\.\\s+(.+?)(?:\\s*\\(Expected:[^)]*\\))?\\s*$");

    public record ValidationQuestion(int number, String question, boolean expectNotFound,
                                     List<String> expectedSources, List<String> expectedKeywords) {

        /** True when the answer contains an expected keyword and cites an acceptable source (or correctly declines). */
        public boolean isCorrect(String status, String answer, List<String> sources) {
            if (expectNotFound) {
                return "NOT_FOUND".equals(status) && sources.isEmpty();
            }
            if (!"ANSWERED".equals(status)) {
                return false;
            }
            String a = normalize(answer);
            boolean keyword = expectedKeywords.isEmpty() || expectedKeywords.stream().anyMatch(k -> a.contains(normalize(k)));
            return keyword && sourceCorrect(sources);
        }

        /**
         * Lower-case and fold typographic characters to ASCII: LLMs such as gpt-oss write narrow no-break spaces
         * (U+202F, "1 business day"), non-breaking hyphens (U+2011, "full-time") and curly apostrophes, which must
         * still match the plain-ASCII answer key.
         */
        static String normalize(String text) {
            return text.replaceAll("\\p{Zs}+", " ")
                    .replaceAll("\\p{Pd}", "-")
                    .replaceAll("[‘’ʼ]", "'")
                    .toLowerCase(Locale.ROOT);
        }

        public boolean sourceCorrect(List<String> sources) {
            return expectNotFound ? sources.isEmpty() : sources.stream().anyMatch(expectedSources::contains);
        }
    }

    private final AppProperties properties;
    private List<ValidationQuestion> cached;

    public ValidationSet(AppProperties properties) {
        this.properties = properties;
    }

    public synchronized List<ValidationQuestion> questions() {
        if (cached == null) {
            cached = load();
        }
        return cached;
    }

    private List<ValidationQuestion> load() {
        DefaultResourceLoader loader = new DefaultResourceLoader();
        String questionsText = read(loader.getResource(properties.getKnowledgeBase().getValidationQuestions()));
        String keyText = read(loader.getResource("classpath:validation/rag-evaluation-key.txt"));
        Map<Integer, String[]> key = new HashMap<>();
        for (String line : keyText.lines().toList()) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split("\\|", -1);
            key.put(Integer.parseInt(parts[0].strip()), parts);
        }
        List<ValidationQuestion> out = new ArrayList<>();
        for (String line : questionsText.lines().toList()) {
            Matcher m = QUESTION.matcher(line.strip());
            if (!m.matches()) {
                continue;
            }
            int n = Integer.parseInt(m.group(1));
            String[] k = key.get(n);
            boolean notFound = line.contains("Expected: not found") || (k != null && "NOT_FOUND".equals(k[1].strip()));
            List<String> sources = k == null || notFound ? List.of() : split(k[1]);
            List<String> keywords = k == null || k.length < 3 ? List.of() : split(k[2]);
            out.add(new ValidationQuestion(n, m.group(2).strip(), notFound, sources, keywords));
        }
        return List.copyOf(out);
    }

    private static List<String> split(String s) {
        return Arrays.stream(s.split(";")).map(String::strip).filter(x -> !x.isEmpty()).toList();
    }

    private static String read(Resource r) {
        try (var in = r.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + r.getDescription(), e);
        }
    }
}
