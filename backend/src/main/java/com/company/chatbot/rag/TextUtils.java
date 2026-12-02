package com.company.chatbot.rag;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Small lexical helpers used for deduplication and query processing. */
public final class TextUtils {

    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "for", "with", "at", "by", "from", "as",
            "is", "are", "was", "were", "be", "been", "being", "do", "does", "did", "i", "me", "my", "we", "our",
            "you", "your", "it", "its", "this", "that", "these", "those", "there", "what", "which", "who", "whom",
            "how", "when", "where", "why", "can", "could", "should", "would", "will", "shall", "may", "might",
            "must", "have", "has", "had", "get", "got", "any", "some", "about", "into", "than", "then", "so",
            "if", "not", "no", "yes", "up", "per", "each", "every", "many", "much", "please", "tell");

    private TextUtils() { }

    /** Lower-cased content words (stopwords removed, crude plural stemming). */
    public static Set<String> contentWords(String text) {
        Set<String> words = new LinkedHashSet<>();
        if (text == null) {
            return words;
        }
        for (String raw : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (raw.length() < 2 || STOPWORDS.contains(raw)) {
                continue;
            }
            words.add(stem(raw));
        }
        return words;
    }

    static String stem(String w) {
        if (w.length() > 4 && w.endsWith("ies")) {
            return w.substring(0, w.length() - 3) + "y";
        }
        if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss")) {
            return w.substring(0, w.length() - 1);
        }
        return w;
    }

    public static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return 1.0;
        }
        int inter = 0;
        for (String s : a) {
            if (b.contains(s)) {
                inter++;
            }
        }
        int union = a.size() + b.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    public static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
