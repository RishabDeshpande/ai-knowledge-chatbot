package com.company.chatbot.verification;

import com.company.chatbot.evaluation.AnswerChecks;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lexical-structural features of a claim or an evidence sentence: content-word roots, quantities (value, unit, rate,
 * bound), negation, obligation strength, qualifiers and exception clauses. Deterministic and purely lexical: two
 * texts with the same features may still mean different things, and a paraphrase with different words is missed.
 */
public record TextFeatures(String normalized, Set<String> words, Set<String> terms, List<Quantity> quantities, boolean negated,
                           boolean obligation, boolean qualified, boolean exception, boolean conditional,
                           boolean universal) {

    public enum Bound { UP_TO, AT_LEAST, EXACT }

    /**
     * @param value canonical number ("6000", "1.5") or 24-hour time ("17:00")
     * @param unit  day, week, night, hour, minute, month, year, time, inr, percent, or null when none is stated
     * @param per   the rate unit ("per night" → night), or null
     */
    public record Quantity(String value, String unit, String per, Bound bound, String qualifier) {
        public Quantity(String value, String unit, String per, Bound bound) {
            this(value, unit, per, bound, null);
        }
    }

    /** Day qualifiers that change what a count means: "calendar" days differ from "business"/"working" days. */
    private static final Map<String, String> DAY_QUALIFIERS = Map.of("calendar", "calendar", "business", "business",
            "working", "working");

    private static final Pattern TOKEN = Pattern.compile("\\d+\\.\\d+|[a-z0-9]+(?:[:'][a-z0-9]+)?");
    private static final Map<String, String> WORD_NUMBERS = Map.ofEntries(
            Map.entry("one", "1"), Map.entry("two", "2"), Map.entry("three", "3"), Map.entry("four", "4"),
            Map.entry("five", "5"), Map.entry("six", "6"), Map.entry("seven", "7"), Map.entry("eight", "8"),
            Map.entry("nine", "9"), Map.entry("ten", "10"), Map.entry("eleven", "11"), Map.entry("twelve", "12"),
            Map.entry("fifteen", "15"), Map.entry("twenty", "20"), Map.entry("thirty", "30"));
    private static final Map<String, String> UNITS = Map.ofEntries(
            Map.entry("day", "day"), Map.entry("days", "day"), Map.entry("week", "week"), Map.entry("weeks", "week"),
            Map.entry("night", "night"), Map.entry("nights", "night"), Map.entry("hour", "hour"), Map.entry("hours", "hour"),
            Map.entry("minute", "minute"), Map.entry("minutes", "minute"), Map.entry("month", "month"),
            Map.entry("months", "month"), Map.entry("year", "year"), Map.entry("years", "year"),
            Map.entry("percent", "percent"), Map.entry("%", "percent"));
    private static final Set<String> CURRENCY = Set.of("inr", "rs", "rupee", "rupees", "₹");
    /** Words that may sit between a number and its unit ("24 working days", "1 business day"). */
    private static final Set<String> UNIT_ADJECTIVES = Set.of("working", "business", "calendar", "unused", "full",
            "consecutive", "additional", "more", "of", "paid", "annual", "sick", "leave");
    private static final Set<String> NEGATIONS = Set.of("not", "no", "never", "cannot", "can't", "won't", "mustn't",
            "shouldn't", "isn't", "aren't", "don't", "doesn't", "didn't", "wasn't", "weren't", "neither", "nor",
            "prohibited", "forbidden", "disallowed", "nobody", "nothing", "without");
    private static final Set<String> OBLIGATION = Set.of("must", "required", "require", "requires", "mandatory", "obliged");
    private static final Pattern OBLIGATION_PHRASE = Pattern.compile("\\b(?:have to|has to|need to|needs to)\\b");
    private static final Pattern QUALIFIER = Pattern.compile(
            "\\b(?:subject to|where practical|normally|generally|eligible|applicable|may|up to|excluding|typically|usually)\\b");
    private static final Pattern EXCEPTION = Pattern.compile("\\b(?:unless|except|exception|excluding|other than)\\b");
    private static final Pattern CONDITIONAL = Pattern.compile("\\b(?:if|when|provided|unless|only if|as long as|exception)\\b");
    private static final Pattern UNIVERSAL = Pattern.compile("\\b(?:always|all|any|every|guaranteed|automatically|unlimited|regardless)\\b");
    /** Words that carry no checkable content in a claim. */
    private static final Set<String> GENERIC = Set.of("policy", "company", "according", "document", "documents",
            "knowledge", "base", "state", "states", "stated", "note", "also", "please", "mention", "mentioned",
            "information", "context", "provided", "available", "answer", "yes", "it", "they", "them", "their", "you",
            "your", "we", "our", "us", "he", "she", "his", "her", "here", "only", "just", "however", "therefore",
            "like", "such", "both", "within", "following", "after", "before", "during", "while");
    private static final Set<String> STOP = Set.of("a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "for",
            "with", "at", "by", "from", "as", "is", "are", "was", "were", "be", "been", "being", "do", "does", "did", "i",
            "me", "my", "this", "that", "these", "those", "there", "what", "which", "who", "whom", "how", "when", "where",
            "why", "can", "could", "should", "would", "will", "shall", "may", "might", "must", "have", "has", "had", "get",
            "got", "so", "if", "then", "than", "into", "about", "per", "each", "up", "out", "over", "under", "its", "not",
            "no", "never", "am", "pm", "upto", "least", "most", "until", "via", "through", "using", "use", "used");
    /** Irregular or suffix-resistant forms mapped to one root. */
    private static final Map<String, String> LEMMAS = Map.ofEntries(
            Map.entry("submission", "submit"), Map.entry("submitted", "submit"), Map.entry("submitting", "submit"),
            Map.entry("submits", "submit"), Map.entry("approval", "approve"), Map.entry("approved", "approve"),
            Map.entry("approvals", "approve"), Map.entry("approving", "approve"), Map.entry("carried", "carry"),
            Map.entry("carries", "carry"), Map.entry("carrying", "carry"), Map.entry("acknowledgement", "acknowledge"),
            Map.entry("acknowledged", "acknowledge"), Map.entry("acknowledgment", "acknowledge"),
            Map.entry("reimbursement", "reimburse"), Map.entry("reimbursable", "reimburse"),
            Map.entry("reimbursed", "reimburse"), Map.entry("reimbursements", "reimburse"),
            Map.entry("receives", "receive"), Map.entry("received", "receive"), Map.entry("receiving", "receive"),
            Map.entry("reported", "report"), Map.entry("reporting", "report"), Map.entry("reports", "report"),
            Map.entry("shared", "share"), Map.entry("sharing", "share"), Map.entry("shares", "share"),
            Map.entry("booked", "book"), Map.entry("booking", "book"), Map.entry("bookings", "book"),
            Map.entry("certifications", "certification"), Map.entry("certificate", "certification"),
            Map.entry("certificates", "certification"), Map.entry("remotely", "remote"),
            Map.entry("reachable", "reach"), Map.entry("reached", "reach"), Map.entry("invoices", "invoice"),
            Map.entry("receipts", "receipt"), Map.entry("expenses", "expense"), Map.entry("employees", "employee"),
            Map.entry("covered", "cover"), Map.entry("coverage", "cover"), Map.entry("covers", "cover"),
            Map.entry("uploaded", "upload"), Map.entry("uploading", "upload"), Map.entry("pasted", "paste"),
            Map.entry("pasting", "paste"), Map.entry("disclose", "disclose"), Map.entry("disclosed", "disclose"),
            Map.entry("asks", "ask"), Map.entry("asked", "ask"), Map.entry("asking", "ask"),
            Map.entry("created", "create"), Map.entry("creating", "create"), Map.entry("permitted", "permit"),
            Map.entry("allowed", "allow"), Map.entry("allows", "allow"), Map.entry("claims", "claim"),
            Map.entry("claimed", "claim"), Map.entry("days", "day"), Map.entry("nights", "night"),
            Map.entry("completion", "complete"), Map.entry("completed", "complete"), Map.entry("completes", "complete"));

    public static TextFeatures of(String text) {
        String n = AnswerChecks.normalize(text).replace('’', '\'');
        List<String> tokens = new ArrayList<>();
        Matcher m = TOKEN.matcher(n);
        while (m.find()) {
            tokens.add(m.group());
        }
        Set<String> terms = new LinkedHashSet<>();
        for (String t : tokens) {
            // unit words are carried by the quantities, not by the terms
            if (t.length() < 2 || STOP.contains(t) || GENERIC.contains(t) || NEGATIONS.contains(t) || isNumber(t)
                    || UNITS.containsKey(t)
                    || WORD_NUMBERS.containsKey(t)) {
                continue;
            }
            terms.add(root(t));
        }
        boolean negated = tokens.stream().anyMatch(NEGATIONS::contains) || n.contains("not permitted")
                || n.contains("not allowed");
        boolean obligation = tokens.stream().anyMatch(OBLIGATION::contains) || OBLIGATION_PHRASE.matcher(n).find();
        return new TextFeatures(n, Set.copyOf(tokens), terms, quantities(tokens, n), negated, obligation, QUALIFIER.matcher(n).find(),
                EXCEPTION.matcher(n).find(), CONDITIONAL.matcher(n).find(), UNIVERSAL.matcher(n).find());
    }

    /** Content-word root: lemma table, then plural/verb suffixes. */
    public static String root(String word) {
        String w = word.toLowerCase();
        String lemma = LEMMAS.get(w);
        if (lemma != null) {
            return lemma;
        }
        if (w.length() > 5 && w.endsWith("ies")) {
            return w.substring(0, w.length() - 3) + "y";
        }
        for (String suffix : new String[]{"ing", "ed"}) {
            if (w.length() > suffix.length() + 3 && w.endsWith(suffix)) {
                String stem = w.substring(0, w.length() - suffix.length());
                if (stem.length() > 3 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2)) {
                    stem = stem.substring(0, stem.length() - 1);   // "submitted" → "submit"
                }
                return stem;
            }
        }
        if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us")) {
            return w.substring(0, w.length() - 1);
        }
        return w;
    }

    /** Comparable dimension of a unit: two quantities of one dimension but different value or unit conflict. */
    public static String dimension(String unit) {
        if (unit == null) return null;
        return switch (unit) {
            case "minute", "hour", "day", "week", "month", "year", "night" -> "duration";
            default -> unit;
        };
    }

    private static boolean isNumber(String t) {
        return t.matches("\\d+(?:[.:]\\d+)?");
    }

    private static List<Quantity> quantities(List<String> tokens, String normalized) {
        List<Quantity> out = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            String value = isNumber(t) ? t : WORD_NUMBERS.get(t);
            if (value == null) {
                continue;
            }
            boolean word = !isNumber(t);
            String unit = null;
            boolean time = value.contains(":");
            String qualifier = null;
            // currency before the number: "inr 6000"
            if (i > 0 && CURRENCY.contains(tokens.get(i - 1))) {
                unit = "inr";
            }
            int j = i + 1;
            if (j < tokens.size() && (tokens.get(j).equals("am") || tokens.get(j).equals("pm"))) {
                value = clock(value, tokens.get(j).equals("pm"));
                unit = "time";
                time = true;
                j++;
            } else if (time) {
                unit = "time";
            }
            if (unit == null) {
                for (int k = j; k < Math.min(tokens.size(), j + 4); k++) {
                    String u = UNITS.get(tokens.get(k));
                    qualifier = DAY_QUALIFIERS.getOrDefault(tokens.get(k), qualifier);
                    if (u != null) {
                        unit = u;
                        j = k + 1;
                        break;
                    }
                    if (!UNIT_ADJECTIVES.contains(tokens.get(k))) {
                        break;
                    }
                }
            }
            if (word && unit == null) {
                continue;   // "one of the employees" is not a quantity
            }
            String per = null;
            for (int k = j; k < Math.min(tokens.size(), j + 4); k++) {
                String marker = tokens.get(k);
                if (marker.equals("per") || marker.equals("each") || marker.equals("every") || marker.equals("a") && k > j) {
                    for (int u = k + 1; u < Math.min(tokens.size(), k + 3); u++) {   // "per calendar year"
                        if (UNITS.containsKey(tokens.get(u))) {
                            per = UNITS.get(tokens.get(u));
                            break;
                        }
                        if (!UNIT_ADJECTIVES.contains(tokens.get(u))) {
                            break;
                        }
                    }
                    break;
                }
            }
            out.add(new Quantity(canonical(value), unit, per, bound(tokens, i), qualifier));
        }
        return out;
    }

    private static Bound bound(List<String> tokens, int i) {
        String before = String.join(" ", tokens.subList(Math.max(0, i - 4), i));
        if (before.matches(".*\\b(?:up to|at most|maximum(?: of)?|no more than|not more than|within|upto|max)( (?:inr|rs))?$")) {
            return Bound.UP_TO;
        }
        if (before.matches(".*\\b(?:at least|minimum(?: of)?|no less than|not less than|more than|over)( (?:inr|rs))?$")) {
            return Bound.AT_LEAST;
        }
        return Bound.EXACT;
    }

    private static String clock(String value, boolean pm) {
        String[] hm = value.split(":");
        int h = Integer.parseInt(hm[0]);
        int min = hm.length > 1 ? Integer.parseInt(hm[1]) : 0;
        if (pm && h < 12) h += 12;
        if (!pm && h == 12) h = 0;
        return String.format("%02d:%02d", h, min);
    }

    private static String canonical(String n) {
        if (n.contains(":")) {
            String[] hm = n.split(":");
            return String.format("%02d:%s", Integer.parseInt(hm[0]), hm[1]);
        }
        String s = n.contains(".") ? n.replaceAll("0+$", "").replaceAll("\\.$", "") : n;
        return s.replaceFirst("^0+(?=\\d)", "");
    }
}
