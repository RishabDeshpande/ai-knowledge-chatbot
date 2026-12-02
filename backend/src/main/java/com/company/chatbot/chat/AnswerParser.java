package com.company.chatbot.chat;

import com.company.chatbot.llm.PromptBuilderConstants;
import com.company.chatbot.rag.IndexedChunk;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts the answer and the "Sources:" line from the model output. Cited sources are intersected with the files
 * that were actually in the prompt, so the model can never introduce a document reference that was not retrieved.
 */
@Component
public class AnswerParser {

    private static final Pattern SOURCES_LINE = Pattern.compile("(?im)^[ \\t]*[*_]*sources?[*_]*[ \\t]*:[ \\t]*(.*)$");
    private static final Pattern INLINE_SOURCES = Pattern.compile("(?i)\s+[*_]*sources?[*_]*\s*:\s*([^\n]*?)\s*$");
    private static final String NOT_FOUND_MARKER = "could not find that information";

    public record ParsedAnswer(String answer, List<String> sources, boolean notFound, boolean sourcesInferred) { }

    public ParsedAnswer parse(String raw, List<IndexedChunk> contextChunks) {
        List<String> allowed = contextChunks.stream().map(IndexedChunk::sourceFile).distinct().toList();
        String text = raw == null ? "" : raw.strip();
        String sourcesPart = null;
        Matcher m = SOURCES_LINE.matcher(text);
        int start = -1;
        int end = -1;
        while (m.find()) {
            start = m.start();
            end = m.end();
            sourcesPart = m.group(1);
        }
        if (start >= 0) {
            text = (text.substring(0, start) + text.substring(end)).strip();
        } else {
            // models sometimes append "Sources: X" to the last sentence instead of a new line
            Matcher inline = INLINE_SOURCES.matcher(text);
            if (inline.find()) {
                sourcesPart = inline.group(1);
                text = text.substring(0, inline.start()).strip();
            }
        }
        boolean notFound = text.isEmpty() || text.toLowerCase(Locale.ROOT).contains(NOT_FOUND_MARKER);
        if (notFound) {
            return new ParsedAnswer(text.isEmpty() ? PromptBuilderConstants.NOT_FOUND : text, List.of(), true, false);
        }
        if (sourcesPart != null) {
            List<String> cited = match(sourcesPart, allowed);
            if (!cited.isEmpty()) {
                return new ParsedAnswer(text, cited, false, false);
            }
        }
        return new ParsedAnswer(text, allowed, false, true);
    }

    private static List<String> match(String sourcesPart, List<String> allowed) {
        Set<String> out = new LinkedHashSet<>();
        for (String token : sourcesPart.split("[,;]")) {
            String t = token.replaceAll("[`*\"'\\[\\]()]", "").strip().toLowerCase(Locale.ROOT);
            if (t.isEmpty() || t.equals("none")) {
                continue;
            }
            for (String a : allowed) {
                String al = a.toLowerCase(Locale.ROOT);
                String base = al.replaceAll("\\.[a-z0-9]+$", "");
                if (t.equals(al) || t.equals(base) || t.replace(' ', '_').equals(base)) {
                    out.add(a);
                }
            }
        }
        return new ArrayList<>(out);
    }
}
