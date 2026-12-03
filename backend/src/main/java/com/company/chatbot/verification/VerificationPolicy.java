package com.company.chatbot.verification;

import com.company.chatbot.llm.PromptBuilderConstants;
import com.company.chatbot.rag.IndexedChunk;
import com.company.chatbot.verification.AnswerVerification.ClaimResult;
import com.company.chatbot.verification.AnswerVerification.Evidence;
import com.company.chatbot.verification.AnswerVerification.Outcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Verifies a generated answer and applies the configured policy. Verification can never break a chat: any failure
 * yields an ERROR result and the answer is shown with a note saying it was not verified.
 */
@Component
public class VerificationPolicy {

    private static final Logger log = LoggerFactory.getLogger(VerificationPolicy.class);
    static final String WITHHELD_SUFFIX = " A drafted answer was withheld because it conflicted with the retrieved documents.";
    static final String NOTE_PREFIX = "Verification note (automatic check against the retrieved documents): ";
    static final String ERROR_NOTE = "Verification note: the automatic check of this answer against the documents was unavailable.";
    private static final int MAX_NOTE_ITEMS = 3;

    private final ClaimVerifier verifier;
    private final VerificationProperties props;

    public VerificationPolicy(ClaimVerifier verifier, VerificationProperties props) {
        this.verifier = verifier;
        this.props = props;
    }

    /** The answer and status to show, with the verification that produced them (null when the policy is OFF). */
    public record Decision(String answer, String status, AnswerVerification verification) { }

    public Decision apply(String answer, String status, List<IndexedChunk> promptChunks, Collection<String> citedSources,
                          boolean citationsInferred) {
        VerificationProperties.Policy policy = props.getPolicy();
        if (policy == VerificationProperties.Policy.OFF || !"ANSWERED".equals(status)) {
            return new Decision(answer, status, null);
        }
        AnswerVerification v;
        try {
            v = verifier.verify(answer, promptChunks, citedSources, citationsInferred);
        } catch (RuntimeException | StackOverflowError | LinkageError e) {   // never let the checker break a chat
            log.warn("Claim verification failed: {}", e.getClass().getSimpleName());
            AnswerVerification error = new AnswerVerification(ClaimVerifier.METHOD, "ERROR", "NONE", Map.of(), List.of(),
                    null, null, 0, null, null);
            if (policy == VerificationProperties.Policy.QUALIFY) {
                return new Decision(answer + "\n\n" + ERROR_NOTE, status, error.withPolicy("QUALIFIED", ERROR_NOTE, answer, status));
            }
            return new Decision(answer, status, error);
        }
        if (policy == VerificationProperties.Policy.ANNOTATE || v.total() == 0) {
            return new Decision(answer, status, v);
        }
        if (v.count(Outcome.CONTRADICTED) == v.total()) {
            String withheld = PromptBuilderConstants.NOT_FOUND + WITHHELD_SUFFIX;
            return new Decision(withheld, "NOT_FOUND", v.withPolicy("WITHHELD", null, answer, status));
        }
        if (v.count(Outcome.SUPPORTED) == v.total()) {
            return new Decision(answer, status, v);
        }
        String note = note(v);
        return new Decision(answer + "\n\n" + note, status, v.withPolicy("QUALIFIED", note, answer, status));
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** JSON stored with the assistant message (original answer excluded); null when there is nothing to store. */
    public static String toJson(AnswerVerification v) {
        if (v == null) {
            return null;
        }
        try {
            return JSON.writeValueAsString(v);
        } catch (Exception e) {
            return null;
        }
    }

    static String note(AnswerVerification v) {
        List<String> items = new ArrayList<>();
        int extra = 0;
        for (ClaimResult r : v.claims()) {
            if (r.outcome() == Outcome.SUPPORTED) {
                continue;
            }
            if (items.size() >= MAX_NOTE_ITEMS) {
                extra++;
                continue;
            }
            String claim = "“" + r.text() + "”";
            switch (r.outcome()) {
                case CONTRADICTED -> {
                    Evidence e = r.evidence().get(0);
                    items.add(claim + " conflicts with " + e.source() + (e.section() == null ? "" : " (" + e.section() + ")")
                            + ": “" + e.excerpt().replaceAll("[.]+$", "") + "”");
                }
                case UNSUPPORTED -> items.add(claim + " could not be confirmed in the retrieved documents");
                case PARTIALLY_SUPPORTED -> items.add(claim + " is only partly supported by the retrieved documents");
                default -> items.add(claim + " could not be checked (" + lowerFirst(r.explanation()) + ")");
            }
        }
        return NOTE_PREFIX + String.join("; ", items) + (extra > 0 ? "; and " + extra + " more" : "") + ".";
    }

    private static String lowerFirst(String s) {
        if (s == null || s.isEmpty()) return "no detail";
        String t = s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
        return Character.toLowerCase(t.charAt(0)) + t.substring(1);
    }
}
