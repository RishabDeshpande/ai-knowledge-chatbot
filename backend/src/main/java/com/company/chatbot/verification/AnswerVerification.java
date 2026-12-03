package com.company.chatbot.verification;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;
import java.util.Map;

/**
 * Result of verifying one generated answer, claim by claim, against the chunks that were in its prompt.
 *
 * @param method        how claims were checked; always {@value ClaimVerifier#METHOD} (lexical-structural, not semantic)
 * @param status        NOT_APPLICABLE (no factual claims), VERIFIED (every claim supported), PARTIALLY_VERIFIED,
 *                      UNVERIFIED (no claim supported), CONTRADICTED (at least one claim conflicts with the evidence),
 *                      ERROR (the verifier failed; the answer is shown unchanged and says so)
 * @param action        what the policy did: NONE, QUALIFIED (a verification note was appended), WITHHELD (the answer
 *                      was replaced by the not-found message because every claim conflicted with the evidence)
 * @param note          the note appended to the answer, or null
 * @param originalAnswer the generated answer before the policy changed it; never serialised to clients
 */
public record AnswerVerification(String method, String status, String action, Map<String, Integer> counts,
                                 List<ClaimResult> claims, CitationAlignment citations, String note,
                                 long durationMicros, @JsonIgnore String originalAnswer,
                                 @JsonIgnore String originalStatus) {

    public enum Outcome { SUPPORTED, PARTIALLY_SUPPORTED, CONTRADICTED, UNSUPPORTED, UNVERIFIABLE }

    /**
     * @param strength     0-1: importance-weighted share of the claim's content words found in the evidence (with
     *                     every quantity matching); a lexical measure, not a probability of truth
     * @param confidence   HIGH / MEDIUM / LOW
     * @param citedSource  whether a supporting document is among the answer's cited sources (null if not supported)
     */
    public record ClaimResult(int index, String text, String sentence, Outcome outcome, double strength,
                             String confidence, List<Evidence> evidence, String explanation, Boolean citedSource) { }

    /** An evidence excerpt from a chunk that was in the prompt. relation: SUPPORTS, CONTRADICTS or RELATED. */
    public record Evidence(String source, String section, String chunkId, String excerpt, String relation) { }

    /**
     * @param cited              documents the answer cited
     * @param inferred           the answer cited nothing, so its sources were inferred from the prompt
     * @param citedWithoutSupport cited documents that support none of the claims
     * @param supportNotCited    documents that support a claim but were not cited
     */
    public record CitationAlignment(List<String> cited, boolean inferred, List<String> citedWithoutSupport,
                                    List<String> supportNotCited) { }

    public int count(Outcome o) {
        return counts == null ? 0 : counts.getOrDefault(o.name(), 0);
    }

    public int flagged() {
        return count(Outcome.CONTRADICTED) + count(Outcome.UNSUPPORTED);
    }

    public int total() {
        return claims == null ? 0 : claims.size();
    }

    AnswerVerification withPolicy(String newAction, String newNote, String original, String originalStat) {
        return new AnswerVerification(method, status, newAction, counts, claims, citations, newNote, durationMicros,
                original, originalStat);
    }
}
