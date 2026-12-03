package com.company.chatbot.evaluation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A loaded, validated evaluation dataset.
 *
 * @param sha256   SHA-256 of the file content with line endings normalised (identical on CRLF and LF checkouts)
 * @param problems structural problems; a dataset with problems cannot be run
 */
public record EvalDataset(String name, String version, String created, String description, String sha256,
                          List<EvalCase> cases, List<String> problems) {

    public enum Category { SINGLE_FACT, MULTI_CHUNK, MULTI_DOC, FOLLOW_UP, INSUFFICIENT_INFO, OUT_OF_SCOPE, ADVERSARIAL }

    public enum Split { CALIBRATION, HELD_OUT }

    public enum Behavior { ANSWER, ABSTAIN }

    /** One chunk of the knowledge base, identified by document file and section heading. */
    public record EvidenceRef(String source, String section) {
        public static EvidenceRef parse(String ref) {
            int i = ref == null ? -1 : ref.indexOf('#');
            if (i <= 0 || i == ref.length() - 1) {
                throw new IllegalArgumentException("evidence must look like 'Document.txt#Section': " + ref);
            }
            return new EvidenceRef(ref.substring(0, i).strip(), ref.substring(i + 1).strip());
        }

        public String key() {
            return source + "#" + section;
        }
    }

    /**
     * @param turns    earlier user turns of the same conversation, then the evaluated question (last)
     * @param evidence groups of acceptable chunks: every group must be retrieved; any chunk of a group satisfies it
     * @param facts    groups of acceptable answer variants: every group must appear in the answer
     */
    public record EvalCase(String id, Category category, Split split, Behavior behavior, List<String> turns,
                           List<List<EvidenceRef>> evidence, List<List<String>> facts, List<String> forbidden,
                           String notes) {
        public String question() {
            return turns.get(turns.size() - 1);
        }

        public List<String> priorTurns() {
            return turns.subList(0, turns.size() - 1);
        }

        public boolean expectsAnswer() {
            return behavior == Behavior.ANSWER;
        }

        /** Documents that hold the expected evidence (any of them is an acceptable citation for its group). */
        public Set<String> evidenceSources() {
            return evidence.stream().flatMap(List::stream).map(EvidenceRef::source).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    public boolean valid() {
        return problems.isEmpty();
    }

    public List<EvalCase> cases(Split split) {
        return split == null ? cases : cases.stream().filter(c -> c.split() == split).toList();
    }

    public Map<String, Long> countBy(Function<EvalCase, Object> key) {
        return cases.stream().collect(Collectors.groupingBy(c -> String.valueOf(key.apply(c)), LinkedHashMap::new, Collectors.counting()));
    }
}
