package com.company.chatbot.evaluation;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic answer checks. These are lexical and deliberately narrow:
 * <ul>
 *   <li><b>Facts</b>: each expected fact group must appear in the answer as one of its accepted variants, after
 *       normalisation (case, Unicode spaces/dashes/quotes, thousands separators). A match shows the key value is
 *       present; it does not prove the sentence around it is correct, and a correct paraphrase outside the listed
 *       variants is missed.</li>
 *   <li><b>Forbidden content</b>: strings that must not appear (for example an injected false figure).</li>
 *   <li><b>Numeric groundedness</b>: every number in the answer must occur in the retrieved evidence (or the question).
 *       Only numbers are checked; a wrong non-numeric claim is not detected here (claim-level verification is
 *       Phase 2).</li>
 * </ul>
 */
public final class AnswerChecks {

    /**
     * A number written with digit-group separators (comma or no-break space): Western "1,000,000" or Indian
     * "1,00,000" grouping. A plain space is not a separator ("24 300" are two numbers).
     */
    private static final Pattern GROUPED = Pattern.compile(
            "(?<![\\d.])\\d{1,3}(?:(?:[,\\u00a0\\u202f]\\d{2})+[,\\u00a0\\u202f]\\d{3}|(?:[,\\u00a0\\u202f]\\d{3})+)(?!\\d)");
    private static final Pattern SEPARATOR = Pattern.compile("[,\u00a0\u202f]");
    private static final Pattern LIST_MARKER = Pattern.compile("(?m)^\\s*(?:\\d+[.)]|[-*•])\\s+");
    private static final Pattern NUMBER = Pattern.compile("(?<![a-z0-9.])\\d+(?:\\.\\d+)?(?![0-9])");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private AnswerChecks() { }

    /** Lower case, NFKC, Unicode spaces/dashes/apostrophes folded, thousands separators removed, whitespace collapsed. */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        // Separators first: NFKC turns a no-break space into an ordinary one.
        String s = GROUPED.matcher(text).replaceAll(m -> SEPARATOR.matcher(m.group()).replaceAll(""));
        s = Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("\\p{Zs}", " ")
                .replaceAll("\\p{Pd}", "-")
                .replace('‘', '\'').replace('’', '\'').replace('“', '"').replace('”', '"');
        return SPACES.matcher(s).replaceAll(" ").strip();
    }

    /** True if the normalised text contains the variant at a word start ("receipt" matches "receipts", "2" not "24"). */
    public static boolean containsVariant(String normalizedText, String variant) {
        String v = normalize(variant);
        if (v.isEmpty()) {
            return false;
        }
        String regex = "(?<![a-z0-9])" + Pattern.quote(v) + (Character.isDigit(v.charAt(v.length() - 1)) ? "(?![0-9])" : "");
        return Pattern.compile(regex).matcher(normalizedText).find();
    }

    public record FactResult(int groups, int matched, List<String> missing) {
        public double score() {
            return groups == 0 ? 1.0 : (double) matched / groups;
        }

        public boolean allMatched() {
            return matched == groups;
        }
    }

    public static FactResult facts(String answer, List<List<String>> factGroups) {
        String a = normalize(answer);
        int matched = 0;
        List<String> missing = new ArrayList<>();
        for (List<String> group : factGroups) {
            if (group.stream().anyMatch(v -> containsVariant(a, v))) {
                matched++;
            } else {
                missing.add(String.join(" | ", group));
            }
        }
        return new FactResult(factGroups.size(), matched, missing);
    }

    public static List<String> forbiddenHits(String answer, List<String> forbidden) {
        String a = normalize(answer);
        return forbidden.stream().filter(f -> containsVariant(a, f)).toList();
    }

    /** Numbers in the text (list markers such as "1." at line start are ignored). */
    public static Set<String> numbers(String text) {
        String t = normalize(LIST_MARKER.matcher(text == null ? "" : text).replaceAll(" "));
        Set<String> out = new LinkedHashSet<>();
        Matcher m = NUMBER.matcher(t);
        while (m.find()) {
            out.add(canonicalNumber(m.group()));
        }
        return out;
    }

    /** Numbers in the answer that appear neither in the evidence nor in the question. */
    public static List<String> ungroundedNumbers(String answer, String evidenceText, String question) {
        Set<String> allowed = new LinkedHashSet<>(numbers(evidenceText));
        allowed.addAll(numbers(question));
        return numbers(answer).stream().filter(n -> !allowed.contains(n)).toList();
    }

    private static String canonicalNumber(String n) {
        String s = n.contains(".") ? n.replaceAll("0+$", "").replaceAll("\\.$", "") : n;
        s = s.replaceFirst("^0+(?=\\d)", "");
        return s;
    }
}
