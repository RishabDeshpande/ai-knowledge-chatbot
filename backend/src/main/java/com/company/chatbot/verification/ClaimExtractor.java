package com.company.chatbot.verification;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Splits an answer into independently checkable factual claims.
 * <ol>
 *   <li>Markdown, list markers and inline source tags are removed; the text is split into sentences (abbreviations
 *       such as "e.g." and decimals are not sentence ends) and list items.</li>
 *   <li>Non-factual sentences are skipped: greetings, offers of help, questions, the not-found message, and
 *       sentences with no checkable content. A leading "According to the policy," is dropped from the claim.</li>
 *   <li>A sentence is split at "; ", ", and", " and", ", but", ", while" only when every part has its own content
 *       (two content words, or a number and a content word) and a predicate (a verb, modal or number), so
 *       "hotels and meals are reimbursed" stays one claim while "you get 24 days, and up to 5 can be carried
 *       forward" becomes two. Conditions ("if", "unless", "subject to") stay attached to the claim they belong to.</li>
 * </ol>
 */
public final class ClaimExtractor {

    public record Claim(int index, String text, String sentence) { }

    private static final Pattern MARKDOWN = Pattern.compile("[*_`#>]+");
    private static final Pattern LIST_MARKER = Pattern.compile("(?m)^\\s*(?:\\d+[.)]|[-•*])\\s+");
    private static final Pattern SOURCE_TAG = Pattern.compile("(?i)\\[[^\\]]*\\.(?:txt|md|pdf)[^\\]]*\\]|\\((?:source|sources)\\s*:[^)]*\\)");
    private static final Pattern ABBREVIATIONS = Pattern.compile("(?i)\\b(e\\.g|i\\.e|etc|approx|vs|no|incl)\\.");
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?])\\s+(?=[\"“(A-Z0-9])|\\n+");
    private static final Pattern NON_FACTUAL = Pattern.compile("(?i)^(?:hi|hello|hey|sure|certainly|of course|great question|"
            + "good question|happy to help|glad to help|thanks|thank you|you're welcome|let me know|feel free|i hope|hope this|"
            + "if you have (?:any )?(?:other|more|further) questions|is there anything else|please let me know)\\b"
            + "|^sources?\\s*:");
    private static final Pattern NOT_FOUND = Pattern.compile("(?i)could not find that information|not (?:found|available) in the (?:available )?knowledge base");
    private static final Pattern LEAD_IN = Pattern.compile("(?i)^(?:according to|based on|as per|per|under)\\s+(?:the\\s+)?[^,]{1,60},\\s*");
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("(?i);\\s+|,\\s+(?:and|but|while|whereas)\\s+|\\s+(?:and also|but)\\s+|\\s+and\\s+(?=\\S)");
    private static final Pattern CLAUSE_SPLIT_COMMA = Pattern.compile("(?i);\\s+|,\\s+(?:and|but|while|whereas)\\s+");
    private static final Pattern CONDITION = Pattern.compile("(?i)\\b(?:unless|if|except|provided|subject to|when|where)\\b");
    private static final Set<String> PREDICATES = Set.of("is", "are", "was", "be", "can", "cannot", "can't", "may", "must",
            "should", "will", "won't", "need", "needs", "require", "requires", "required", "receive", "receives", "get",
            "gets", "have", "has", "apply", "applies", "include", "includes", "cover", "covers", "allow", "allows",
            "allowed", "permitted", "reimbursed", "reimbursable", "submitted", "reported", "approved", "shared",
            "carried", "acknowledge", "acknowledges", "report", "submit", "use", "keep", "retain", "remain", "work");

    private ClaimExtractor() { }

    public static List<Claim> extract(String answer) {
        List<Claim> claims = new ArrayList<>();
        if (answer == null || answer.isBlank()) {
            return claims;
        }
        String text = SOURCE_TAG.matcher(answer).replaceAll("");
        text = LIST_MARKER.matcher(text).replaceAll("\n");
        text = MARKDOWN.matcher(text).replaceAll("");
        text = ABBREVIATIONS.matcher(text).replaceAll("$1․");   // protect abbreviation dots
        for (String raw : SENTENCE_END.split(text)) {
            String sentence = raw.replace('․', '.').strip();
            if (sentence.isEmpty() || !isFactual(sentence)) {
                continue;
            }
            String body = LEAD_IN.matcher(sentence).replaceFirst("");
            for (String part : clauses(body)) {
                claims.add(new Claim(claims.size() + 1, part, sentence));
            }
        }
        return claims;
    }

    static boolean isFactual(String sentence) {
        String s = sentence.strip();
        if (s.endsWith("?") || NON_FACTUAL.matcher(s).find() || NOT_FOUND.matcher(s).find()) {
            return false;
        }
        TextFeatures f = TextFeatures.of(s);
        return f.terms().size() >= 2 || (!f.quantities().isEmpty() && !f.terms().isEmpty());
    }

    /** Splits a sentence into clauses only where each clause can stand as its own claim. */
    static List<String> clauses(String sentence) {
        // Inside a condition ("unless the service and use case have been approved") a bare "and" joins the condition's
        // own parts, so only "; " and comma-led conjunctions split such a sentence.
        String[] parts = (CONDITION.matcher(sentence).find() ? CLAUSE_SPLIT_COMMA : CLAUSE_SPLIT).split(sentence);
        if (parts.length < 2) {
            return List.of(trimPunctuation(sentence));
        }
        for (String p : parts) {
            if (!standalone(p)) {
                return List.of(trimPunctuation(sentence));
            }
        }
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            out.add(trimPunctuation(p));
        }
        return out;
    }

    private static boolean standalone(String part) {
        TextFeatures f = TextFeatures.of(part);
        boolean content = f.terms().size() >= 2 || (!f.quantities().isEmpty() && !f.terms().isEmpty());
        if (!content) {
            return false;
        }
        if (!f.quantities().isEmpty()) {
            return true;
        }
        for (String w : part.toLowerCase(Locale.ROOT).split("[^a-z']+")) {
            if (PREDICATES.contains(w) || (w.length() > 4 && w.endsWith("ed"))) {
                return true;
            }
        }
        return false;
    }

    private static String trimPunctuation(String s) {
        return s.strip().replaceAll("^[,;:\\s]+|[,;:\\s]+$", "");
    }
}
