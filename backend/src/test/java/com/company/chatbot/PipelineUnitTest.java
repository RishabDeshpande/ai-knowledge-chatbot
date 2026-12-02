package com.company.chatbot;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.AppProperties;
import com.company.chatbot.rag.DocumentChunker;
import com.company.chatbot.rag.DraftChunk;
import com.company.chatbot.rag.QueryProcessor;
import com.company.chatbot.rag.SourceDocument;
import com.company.chatbot.rag.TextCleaner;
import com.company.chatbot.token.TokenCounter;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Plain unit tests (no Spring context) for cleaning, chunking, tokenisation and query processing. */
class PipelineUnitTest {

    private final AiProperties ai = new AiProperties();
    private final TokenCounter tokens = new TokenCounter(ai);

    @Test
    void cleanerRemovesBoilerplateAndNormalisesWhitespace() {
        AppProperties app = new AppProperties();
        app.getKnowledgeBase().setBoilerplatePatterns(List.of("^Purpose: Fictional policy", "^Important: This document is fictional"));
        String cleaned = new TextCleaner(app).clean("﻿Leave Policy\r\nPurpose: Fictional policy for x.\r\n\r\n\r\n\r\nAnnual  Leave:   24 days.\r\nImportant: This document is fictional.");
        assertThat(cleaned).isEqualTo("Leave Policy\n\nAnnual Leave: 24 days.");
    }

    @Test
    void chunkerKeepsSectionsIntactWithMetadata() {
        DocumentChunker chunker = new DocumentChunker(tokens, ai);
        SourceDocument doc = new SourceDocument("Leave_Policy.txt", "Employee Leave Policy",
                "Employee Leave Policy\n\nAnnual Leave: 24 days per year.\nSick Leave: 12 days per year.", "h");
        List<DraftChunk> chunks = chunker.chunk(doc);
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).section()).isEqualTo("Annual Leave");
        assertThat(chunks.get(0).content()).isEqualTo("24 days per year.");
        assertThat(chunks.get(1).index()).isEqualTo(1);
        assertThat(chunks.get(0).embeddingText()).startsWith("Employee Leave Policy. Annual Leave:");
    }

    @Test
    void chunkerSplitsLongBlocksWithOverlap() {
        ai.getChunking().setMaxChunkTokens(25);
        DocumentChunker chunker = new DocumentChunker(tokens, ai);
        String longText = "Title\n\nRules: " + String.join(" ", java.util.Collections.nCopies(8, "This is one fairly ordinary sentence of policy text."));
        List<DraftChunk> chunks = chunker.chunk(new SourceDocument("x.txt", "Title", longText, "h"));
        assertThat(chunks.size()).isGreaterThan(2);
        assertThat(chunks).allMatch(c -> c.tokenCount() <= 25);
    }

    @Test
    void tokenCounterCountsAndTruncates() {
        assertThat(tokens.count("")).isZero();
        assertThat(tokens.count("Eligible employees receive 24 working days of annual leave.")).isBetween(8, 16);
        assertThat(tokens.count(tokens.truncate("one two three four five six seven eight", 3))).isLessThanOrEqualTo(3);
    }

    @Test
    void queryCleanupAndFollowUpExpansion() {
        QueryProcessor qp = new QueryProcessor();
        assertThat(qp.cleanup("  Hi!   could you tell me how many sick leave days are provided??? ")).isEqualTo("how many sick leave days are provided?");
        assertThat(qp.isFollowUp("What about sick leave?")).isTrue();
        assertThat(qp.isFollowUp("Can I carry it forward?")).isTrue();
        assertThat(qp.isFollowUp("Does IT ever ask for an employee password?")).isFalse();
        assertThat(qp.retrievalQuery("And for meals?", "What is the hotel limit?")).isEqualTo("What is the hotel limit? And for meals?");
        assertThat(qp.retrievalQuery("How many sick leave days are provided?", "What is the hotel limit?"))
                .isEqualTo("How many sick leave days are provided?");
    }

    @Test
    void answerKeyMatchingFoldsUnicodeSpaces() {
        var q = new com.company.chatbot.experiment.ValidationSet.ValidationQuestion(9, "q", false,
                java.util.List.of("IT_Support_Policy.txt"), java.util.List.of("1 business day"));
        // gpt-oss on Groq writes U+202F (narrow no-break space) between numbers and units
        assertThat(q.isCorrect("ANSWERED", "IT acknowledges a standard ticket within\u202F1\u202Fbusiness day.",
                java.util.List.of("IT_Support_Policy.txt"))).isTrue();
        assertThat(q.isCorrect("ANSWERED", "IT acknowledges a standard ticket within 2 business days.",
                java.util.List.of("IT_Support_Policy.txt"))).isFalse();
        // ... and U+2011 (non-breaking hyphen), as in gpt-oss's "full‑time"
        var q12 = new com.company.chatbot.experiment.ValidationSet.ValidationQuestion(12, "q", false,
                java.util.List.of("Employee_Benefits.txt"), java.util.List.of("full-time"));
        assertThat(q12.isCorrect("ANSWERED", "Eligible full‑time employees are covered by the company’s plan.",
                java.util.List.of("Employee_Benefits.txt"))).isTrue();
        assertThat(q12.isCorrect("ANSWERED", "Eligible part-time employees are covered.",
                java.util.List.of("Employee_Benefits.txt"))).isFalse();
    }
}
