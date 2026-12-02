package com.company.chatbot.rag;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.token.TokenCounter;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structure-aware chunker.
 * <ul>
 *   <li>The first line of a document is its title (stored as metadata, not as a chunk).</li>
 *   <li>Each line/paragraph is a block. A block of the form "Heading: text" becomes a section with that heading.</li>
 *   <li>Blocks within {@code max-chunk-tokens} become one chunk; longer blocks are split into sentence windows
 *       with {@code overlap-sentences} sentences of overlap.</li>
 * </ul>
 * Policy clauses are therefore kept intact, which gives precise retrieval and precise citations.
 */
@Component
public class DocumentChunker {

    private static final Pattern SECTION = Pattern.compile("^([A-Z][A-Za-z0-9 /&()'-]{1,60}):\\s+(.+)$", Pattern.DOTALL);
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[.!?])\\s+(?=[A-Z0-9\"'(])");

    private final TokenCounter tokenCounter;
    private final AiProperties properties;

    public DocumentChunker(TokenCounter tokenCounter, AiProperties properties) {
        this.tokenCounter = tokenCounter;
        this.properties = properties;
    }

    public List<DraftChunk> chunk(SourceDocument doc) {
        int maxTokens = Math.max(20, properties.getChunking().getMaxChunkTokens());
        int overlap = Math.max(0, properties.getChunking().getOverlapSentences());
        List<DraftChunk> chunks = new ArrayList<>();
        List<String> lines = doc.text().lines().toList();
        int index = 0;
        boolean first = true;
        for (String line : splitBlocks(lines)) {
            if (first) {
                first = false;
                if (line.equals(doc.title())) {
                    continue;
                }
            }
            String section = null;
            String body = line;
            Matcher m = SECTION.matcher(line);
            if (m.matches()) {
                section = m.group(1).strip();
                body = m.group(2).strip();
            }
            for (String piece : window(body, maxTokens, overlap)) {
                chunks.add(new DraftChunk(doc.fileName(), doc.title(), section, index++, piece, tokenCounter.count(piece)));
            }
        }
        return chunks;
    }

    /**
     * Each non-blank line starts a block; a following line that is not a "Heading:" line continues the block.
     * The first block (the title) always stands alone.
     */
    private List<String> splitBlocks(List<String> lines) {
        List<String> blocks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : lines) {
            if (line.isBlank()) {
                flush(blocks, current);
            } else if (current.isEmpty()) {
                current.append(line);
            } else if (blocks.isEmpty() || SECTION.matcher(line).matches()) {
                flush(blocks, current);
                current.append(line);
            } else {
                current.append(' ').append(line);
            }
        }
        flush(blocks, current);
        return blocks;
    }

    private static void flush(List<String> blocks, StringBuilder current) {
        if (!current.isEmpty()) {
            blocks.add(current.toString().strip());
            current.setLength(0);
        }
    }

    List<String> window(String text, int maxTokens, int overlap) {
        if (tokenCounter.count(text) <= maxTokens) {
            return List.of(text);
        }
        String[] sentences = SENTENCE_SPLIT.split(text);
        List<String> out = new ArrayList<>();
        int start = 0;
        while (start < sentences.length) {
            StringBuilder sb = new StringBuilder();
            int end = start;
            while (end < sentences.length) {
                String candidate = sb.isEmpty() ? sentences[end] : sb + " " + sentences[end];
                if (!sb.isEmpty() && tokenCounter.count(candidate) > maxTokens) {
                    break;
                }
                sb.setLength(0);
                sb.append(candidate);
                end++;
            }
            String piece = sb.toString();
            if (tokenCounter.count(piece) > maxTokens) {
                piece = tokenCounter.truncate(piece, maxTokens); // a single very long sentence
            }
            out.add(piece);
            if (end >= sentences.length) {
                break;
            }
            start = Math.max(start + 1, end - overlap);
        }
        return out;
    }
}
