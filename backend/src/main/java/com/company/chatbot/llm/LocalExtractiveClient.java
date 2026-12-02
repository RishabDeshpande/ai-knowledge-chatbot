package com.company.chatbot.llm;

import com.company.chatbot.rag.IndexedChunk;
import com.company.chatbot.rag.TextUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Offline, deterministic "provider" selected explicitly with {@code AI_PROVIDER=local}.
 * It does not generate text: it quotes the retrieved policy clause(s) that share key terms with the question,
 * or returns the not-found message. It reports no usage, so tokens are ESTIMATED with the local tokenizer.
 * Useful for demos without an API key and for deterministic tests of the whole pipeline.
 */
public class LocalExtractiveClient implements LlmClient {

    public static final String MODEL = "local-extractive";

    private static final Map<String, List<String>> SYNONYMS = Map.of(
            "wfh", List.of("work", "home", "remote"),
            "remote", List.of("home"),
            "vacation", List.of("annual", "leave"),
            "holiday", List.of("leave"),
            "pto", List.of("leave"),
            "reimbursed", List.of("reimbursable", "reimbursement"),
            "reimburse", List.of("reimbursable", "reimbursement"),
            "submit", List.of("submitted", "submission"),
            "certification", List.of("certifications"));

    @Override
    public String provider() {
        return "local";
    }

    @Override
    public String configurationProblem() {
        return null;
    }

    @Override
    public String effectiveModel(String configuredModel) {
        return MODEL;
    }

    @Override
    public LlmResponse complete(LlmRequest request) {
        Set<String> qWords = expand(TextUtils.contentWords(request.question()));
        List<IndexedChunk> chunks = request.contextChunks() == null ? List.of() : request.contextChunks();
        int best = 0;
        List<int[]> scored = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            int overlap = overlap(qWords, chunks.get(i).words());
            scored.add(new int[]{i, overlap});
            best = Math.max(best, overlap);
        }
        // Require real lexical support: at least two shared terms, or one if the question has only one term.
        int required = Math.min(2, Math.max(1, qWords.size()));
        if (best < required) {
            return new LlmResponse(PromptBuilderConstants.NOT_FOUND + "\nSources: none", null, null, null, MODEL, null, "stop");
        }
        StringBuilder answer = new StringBuilder();
        Set<String> sources = new LinkedHashSet<>();
        int used = 0;
        for (int[] s : scored) {
            if (s[1] >= Math.max(required, best - 1) && used < 2) {
                IndexedChunk c = chunks.get(s[0]);
                if (!answer.isEmpty()) {
                    answer.append(' ');
                }
                answer.append(c.content());
                sources.add(c.sourceFile());
                used++;
            }
        }
        answer.append("\nSources: ").append(String.join(", ", sources));
        return new LlmResponse(answer.toString(), null, null, null, MODEL, null, "stop");
    }

    private static Set<String> expand(Set<String> words) {
        Set<String> out = new HashSet<>(words);
        for (String w : words) {
            for (String syn : SYNONYMS.getOrDefault(w, List.of())) {
                out.addAll(TextUtils.contentWords(syn));
            }
        }
        return out;
    }

    private static int overlap(Set<String> q, Set<String> chunkWords) {
        int n = 0;
        for (String w : q) {
            if (chunkWords.contains(w)) {
                n++;
            }
        }
        return n;
    }
}
