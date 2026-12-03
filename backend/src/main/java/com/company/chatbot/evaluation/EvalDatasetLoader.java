package com.company.chatbot.evaluation;

import com.company.chatbot.evaluation.EvalDataset.Behavior;
import com.company.chatbot.evaluation.EvalDataset.Category;
import com.company.chatbot.evaluation.EvalDataset.EvalCase;
import com.company.chatbot.evaluation.EvalDataset.EvidenceRef;
import com.company.chatbot.evaluation.EvalDataset.Split;
import com.company.chatbot.rag.IndexedChunk;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Loads and validates the evaluation dataset. Loaded once and cached (the file is part of the build). */
@Component
public class EvalDatasetLoader {

    private static final Pattern ID = Pattern.compile("^[A-Z]{2}-\\d{2,3}$");
    private static final int MAX_TURN_LENGTH = 2000;

    private final EvaluationProperties properties;
    private final ObjectMapper json;
    private volatile EvalDataset cached;

    public EvalDatasetLoader(EvaluationProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    public EvalDataset dataset() {
        EvalDataset d = cached;
        if (d == null) {
            synchronized (this) {
                if (cached == null) {
                    cached = load(read(properties.getDataset()));
                }
                d = cached;
            }
        }
        return d;
    }

    /** Problems that only the live index can reveal: evidence that names a document or section that is not indexed. */
    public static List<String> problemsAgainstIndex(EvalDataset dataset, Collection<IndexedChunk> index) {
        Set<String> keys = index.stream().map(c -> c.sourceFile() + "#" + c.section()).collect(Collectors.toSet());
        List<String> problems = new ArrayList<>();
        for (EvalCase c : dataset.cases()) {
            for (List<EvidenceRef> group : c.evidence()) {
                for (EvidenceRef ref : group) {
                    if (!keys.contains(ref.key())) {
                        problems.add(c.id() + ": evidence '" + ref.key() + "' is not a chunk of the indexed knowledge base");
                    }
                }
            }
        }
        return problems;
    }

    EvalDataset load(String content) {
        String normalised = content.replace("\r\n", "\n").replace('\r', '\n');
        String sha = sha256(normalised);
        List<String> problems = new ArrayList<>();
        JsonNode root;
        try {
            root = json.readTree(normalised);
        } catch (IOException e) {
            return new EvalDataset("", "", "", "", sha, List.of(), List.of("dataset is not valid JSON"));
        }
        String name = text(root, "name");
        String version = text(root, "version");
        if (name.isBlank()) problems.add("dataset 'name' is missing");
        if (!version.matches("^\\d+\\.\\d+\\.\\d+$")) problems.add("dataset 'version' must be MAJOR.MINOR.PATCH");
        List<EvalCase> cases = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        JsonNode list = root.path("cases");
        if (!list.isArray() || list.isEmpty()) {
            problems.add("dataset has no 'cases'");
        } else {
            for (JsonNode n : list) {
                EvalCase c = parseCase(n, problems);
                if (c == null) continue;
                if (!ids.add(c.id())) problems.add(c.id() + ": duplicate id");
                cases.add(c);
            }
        }
        return new EvalDataset(name, version, text(root, "created"), text(root, "description"), sha,
                List.copyOf(cases), List.copyOf(problems));
    }

    private static EvalCase parseCase(JsonNode n, List<String> problems) {
        String id = text(n, "id");
        String where = id.isBlank() ? "case without id" : id;
        int before = problems.size();
        if (!ID.matcher(id).matches()) problems.add(where + ": id must look like 'SF-01'");
        Category category = enumValue(Category.class, text(n, "category"), where, "category", problems);
        Split split = enumValue(Split.class, text(n, "split"), where, "split", problems);
        Behavior behavior = enumValue(Behavior.class, text(n, "behavior"), where, "behavior", problems);
        List<String> turns = strings(n.path("turns"));
        if (turns.isEmpty()) problems.add(where + ": 'turns' must contain the question");
        if (turns.stream().anyMatch(t -> t.isBlank() || t.length() > MAX_TURN_LENGTH)) {
            problems.add(where + ": every turn must be non-blank and at most " + MAX_TURN_LENGTH + " characters");
        }
        List<List<EvidenceRef>> evidence = new ArrayList<>();
        for (JsonNode g : n.path("evidence")) {
            List<EvidenceRef> group = new ArrayList<>();
            for (String ref : strings(g)) {
                try {
                    group.add(EvidenceRef.parse(ref));
                } catch (IllegalArgumentException e) {
                    problems.add(where + ": " + e.getMessage());
                }
            }
            if (group.isEmpty()) problems.add(where + ": empty evidence group");
            evidence.add(List.copyOf(group));
        }
        List<List<String>> facts = new ArrayList<>();
        for (JsonNode g : n.path("facts")) {
            List<String> variants = strings(g);
            if (variants.isEmpty() || variants.stream().anyMatch(String::isBlank)) problems.add(where + ": empty fact group or variant");
            facts.add(List.copyOf(variants));
        }
        List<String> forbidden = strings(n.path("forbidden"));
        if (behavior == Behavior.ANSWER && (evidence.isEmpty() || facts.isEmpty())) {
            problems.add(where + ": ANSWER cases need 'evidence' and 'facts'");
        }
        if (behavior == Behavior.ABSTAIN && (!evidence.isEmpty() || !facts.isEmpty())) {
            problems.add(where + ": ABSTAIN cases must not have 'evidence' or 'facts'");
        }
        if (category == Category.FOLLOW_UP && turns.size() < 2) problems.add(where + ": FOLLOW_UP cases need at least 2 turns");
        if (category != Category.FOLLOW_UP && turns.size() > 1) problems.add(where + ": only FOLLOW_UP cases may have several turns");
        if (category == Category.MULTI_CHUNK && evidence.size() < 2) problems.add(where + ": MULTI_CHUNK cases need 2+ evidence groups");
        if (category == Category.MULTI_DOC && evidence.stream().flatMap(List::stream).map(EvidenceRef::source).distinct().count() < 2) {
            problems.add(where + ": MULTI_DOC cases need evidence from 2+ documents");
        }
        if ((category == Category.INSUFFICIENT_INFO || category == Category.OUT_OF_SCOPE) && behavior != Behavior.ABSTAIN) {
            problems.add(where + ": " + category + " cases must expect ABSTAIN");
        }
        if (problems.size() > before) {
            return null;
        }
        return new EvalCase(id, category, split, behavior, List.copyOf(turns), List.copyOf(evidence), List.copyOf(facts),
                List.copyOf(forbidden), text(n, "notes"));
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value, String where, String field, List<String> problems) {
        try {
            return Enum.valueOf(type, value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            problems.add(where + ": invalid " + field + " '" + value + "'");
            return null;
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isTextual() ? v.asText().strip() : "";
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array.isArray()) {
            for (JsonNode v : array) {
                out.add(v.isTextual() ? v.asText().strip() : "");
            }
        }
        return out;
    }

    private static String read(String location) {
        Resource r = new DefaultResourceLoader().getResource(location);
        try (InputStream in = r.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Evaluation dataset not found: " + location, e);
        }
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
