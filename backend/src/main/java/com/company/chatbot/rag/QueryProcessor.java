package com.company.chatbot.rag;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Query cleanup and follow-up handling.
 * Cleanup removes control characters, greetings/filler and noisy punctuation so the embedding focuses on the intent.
 * Follow-ups ("what about sick leave?", "can I carry it forward?") are expanded with the previous user question,
 * so multi-turn questions retrieve the right documents.
 */
@Component
public class QueryProcessor {

    private static final Pattern LEADING_FILLER = Pattern.compile(
            "^(?:(?:hi|hello|hey|dear bot|ok|okay|so|um+|uh+)[,!. ]+)*(?:(?:please|kindly)\\s+)?"
                    + "(?:(?:can|could|would) you (?:please )?(?:tell me|let me know|explain)\\s*|i (?:want|would like|need) to know\\s*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FOLLOW_UP_START = Pattern.compile(
            "^(?:and|also|what about|how about|what if|then|so what|same for)\\b", Pattern.CASE_INSENSITIVE);
    /** "?" followed by more text, or ", and" / " and" followed by a question or auxiliary word. */
    private static final Pattern COMPOUND_SPLIT = Pattern.compile(
            "\\?\\s+(?=\\S)|,?\\s+and\\s+(?=(?:can|could|do|does|did|is|are|how|what|when|who|whom|where|which|why"
                    + "|should|must|may|will|would|i|my)\\b)", Pattern.CASE_INSENSITIVE);
    private static final int MAX_SUB_QUESTIONS = 3;
    private static final int MIN_SUB_QUESTION_LETTERS = 8;
    /** Case-sensitive on purpose: "IT" (the department) is not the pronoun "it". */
    private static final Pattern PRONOUN = Pattern.compile("\\b(?:it|It|that|That|this|This|they|They|them|those|Those|these|These)\\b");

    public String cleanup(String raw) {
        if (raw == null) {
            return "";
        }
        String q = raw.replaceAll("[\\p{Cntrl}]", " ")
                .replaceAll("\\s+", " ")
                .strip();
        q = LEADING_FILLER.matcher(q).replaceFirst("");
        q = q.replaceAll("([?!.])\\1+", "$1")
                .replaceAll("\\s+(please|thanks|thank you)[.!?]*$", "")
                .strip();
        if (q.isEmpty()) {
            q = raw.strip();
        }
        return q;
    }

    public boolean isFollowUp(String cleanedQuestion) {
        String q = cleanedQuestion.toLowerCase(Locale.ROOT);
        return FOLLOW_UP_START.matcher(q).find()
                || PRONOUN.matcher(cleanedQuestion).find()
                || TextUtils.contentWords(cleanedQuestion).size() <= 1;
    }

    /**
     * Splits a compound question into its sub-questions ("What is the hotel limit, and can I claim a certification?")
     * at a question mark followed by more text, or at "and" followed by a question/auxiliary word. A single embedding
     * of a compound question is dominated by its first topic, so the second topic's evidence can rank below the
     * relevance threshold. Returns the whole question when it is not compound (or a part would be too short).
     */
    public List<String> subQuestions(String cleanedQuestion) {
        if (cleanedQuestion == null || cleanedQuestion.isBlank()) {
            return List.of();
        }
        List<String> parts = new ArrayList<>();
        for (String part : COMPOUND_SPLIT.split(cleanedQuestion.strip())) {
            String p = part.strip();
            if (!p.isEmpty()) {
                parts.add(p);
            }
        }
        if (parts.size() < 2 || parts.size() > MAX_SUB_QUESTIONS
                || parts.stream().anyMatch(p -> p.replaceAll("[^\\p{L}]", "").length() < MIN_SUB_QUESTION_LETTERS)) {
            return List.of(cleanedQuestion.strip());
        }
        return List.copyOf(parts);
    }

    /** The text that is embedded for vector search. */
    public String retrievalQuery(String cleanedQuestion, String previousUserQuestion) {
        if (previousUserQuestion != null && !previousUserQuestion.isBlank() && isFollowUp(cleanedQuestion)) {
            return cleanup(previousUserQuestion) + " " + cleanedQuestion;
        }
        return cleanedQuestion;
    }

    /**
     * A follow-up that names its own subject ("What about sick leave?", "And the meal limit?", "What about the CEO's
     * salary?"): it has no pronoun or reference word and at least two content words besides the follow-up marker.
     * Such a question can change the subject, so it is retrieved on its own first (see ChatService).
     * "Can I carry them forward?" or "What about meals?" depend on the earlier turn and are not self-contained.
     */
    public boolean isSelfContained(String cleanedQuestion) {
        if (PRONOUN.matcher(cleanedQuestion).find() || REFERENCE.matcher(cleanedQuestion).find()) {
            return false;
        }
        String rest = FOLLOW_UP_START.matcher(cleanedQuestion.strip()).replaceFirst("");
        return TextUtils.contentWords(rest).size() >= 2;
    }

    /**
     * The conversation context a follow-up is resolved against, or null when the question is not a follow-up (or there
     * is no earlier question). It is the most recent user question; when that question itself depended on the one
     * before it (a pronoun or one-word follow-up), the one before is included too, so a chain such as
     * "Is learning reimbursement available?" → "How do I request it?" → "Who approves it?" keeps its topic.
     * At most {@value #MAX_CONTEXT_TURNS} earlier questions are used, so the retrieval query stays short.
     *
     * @param previousUserQuestions earlier user questions of the conversation, oldest first
     */
    public String conversationContext(String cleanedQuestion, List<String> previousUserQuestions) {
        if (previousUserQuestions == null || previousUserQuestions.isEmpty() || !isFollowUp(cleanedQuestion)) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (int i = previousUserQuestions.size() - 1; i >= 0 && parts.size() < MAX_CONTEXT_TURNS; i--) {
            String p = previousUserQuestions.get(i) == null ? "" : cleanup(previousUserQuestions.get(i));
            if (p.isBlank()) {
                continue;
            }
            parts.add(0, p);
            if (!isFollowUp(p) || isSelfContained(p)) {
                break; // a question that names its own subject anchors the topic
            }
        }
        return parts.isEmpty() ? null : String.join(" ", parts);
    }

    /** Earlier user questions considered for follow-up resolution (the newest ones). */
    public static final int MAX_CONTEXT_TURNS = 2;
    /** Reference words that point back to the previous turn ("there", "the same", "instead"). */
    private static final Pattern REFERENCE = Pattern.compile(
            "\\b(?:there|same|instead|also|too|either|one|ones|him|her|he|she)\\b", Pattern.CASE_INSENSITIVE);
}
