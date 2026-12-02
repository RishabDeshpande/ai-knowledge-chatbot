package com.company.chatbot.rag;

import org.springframework.stereotype.Component;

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

    /** The text that is embedded for vector search. */
    public String retrievalQuery(String cleanedQuestion, String previousUserQuestion) {
        if (previousUserQuestion != null && !previousUserQuestion.isBlank() && isFollowUp(cleanedQuestion)) {
            return cleanup(previousUserQuestion) + " " + cleanedQuestion;
        }
        return cleanedQuestion;
    }
}
