package com.company.chatbot.verification;

import com.company.chatbot.rag.IndexedChunk;
import com.company.chatbot.rag.VectorStore;
import com.company.chatbot.verification.AnswerVerification.CitationAlignment;
import com.company.chatbot.verification.AnswerVerification.ClaimResult;
import com.company.chatbot.verification.AnswerVerification.Evidence;
import com.company.chatbot.verification.AnswerVerification.Outcome;
import com.company.chatbot.verification.ClaimExtractor.Claim;
import com.company.chatbot.verification.TextFeatures.Bound;
import com.company.chatbot.verification.TextFeatures.Quantity;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic claim-level evidence checker. Each claim is compared with every sentence of the chunks that were in
 * the prompt (never with the rest of the knowledge base, and nothing is invented).
 *
 * <p>A claim is SUPPORTED only when one evidence sentence (or two together) contains (a) at least
 * {@code support-coverage} of the claim's content words weighted by how rare each word is across the knowledge
 * base, so shared generic words ("employees", "days", "leave") count little; (b) every word of the claim that names a
 * policy topic (a section-heading word such as "annual", "hotel", "phishing"); (c) every quantity of the claim with
 * the same value, unit, rate ("per night" vs "per day") and no contrary bound ("up to" vs "at least"); and (d) the
 * same polarity (negation). Overstated obligations ("must" where the source says "should"), dropped conditions on a
 * universal claim, and statements around an exception clause ("unless") are at most PARTIALLY_SUPPORTED.
 *
 * <p>This is lexical-structural matching, not semantic entailment: it does not understand paraphrase, and it can
 * mislabel a sentence that reuses the source's words with a different meaning. Its thresholds favour reporting a
 * true claim as unsupported over reporting a false claim as supported.
 */
@Component
public class ClaimVerifier {

    public static final String METHOD = "lexical-structural (deterministic, not semantic)";

    private final VectorStore vectorStore;
    private final VerificationProperties props;
    private volatile Weights weights;

    public ClaimVerifier(VectorStore vectorStore, VerificationProperties props) {
        this.vectorStore = vectorStore;
        this.props = props;
    }

    /** Evidence unit: one sentence of a prompt chunk, with the chunk's section heading. */
    record Unit(IndexedChunk chunk, String excerpt, TextFeatures features, Set<String> heading) { }

    /** Term weights (inverse document frequency over the indexed chunks) and the vocabulary of section headings. */
    record Weights(int size, Map<String, Double> idf, double defaultIdf, Set<String> headingTerms) { }

    private record Match(Unit unit, double coverage, boolean headingOk, int quantityMatches, boolean quantityConflict,
                         boolean quantityMissing, boolean polarityConflict, boolean boundConflict, String conflictDetail,
                         String unknownTerm) { }

    public AnswerVerification verify(String answer, List<IndexedChunk> promptChunks, Collection<String> citedSources,
                                     boolean citationsInferred) {
        long t0 = System.nanoTime();
        String text = answer == null ? "" : answer;
        boolean truncated = text.length() > props.getMaxAnswerChars();
        if (truncated) {
            text = text.substring(0, props.getMaxAnswerChars());
        }
        List<Claim> claims = ClaimExtractor.extract(text);
        Weights w = weights();
        List<Unit> units = units(promptChunks, w);
        List<ClaimResult> results = new ArrayList<>();
        for (Claim c : claims) {
            if (results.size() >= props.getMaxClaims()) {
                results.add(new ClaimResult(c.index(), c.text(), c.sentence(), Outcome.UNVERIFIABLE, 0, "LOW", List.of(),
                        "Not checked: the answer has more than " + props.getMaxClaims() + " claims.", null));
                continue;
            }
            results.add(check(c, units, w, citedSources));
        }
        if (truncated) {
            results.add(new ClaimResult(results.size() + 1, "(remainder of the answer)", "", Outcome.UNVERIFIABLE, 0, "LOW",
                    List.of(), "Not checked: the answer is longer than " + props.getMaxAnswerChars() + " characters.", null));
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Outcome o : Outcome.values()) {
            counts.put(o.name(), (int) results.stream().filter(r -> r.outcome() == o).count());
        }
        return new AnswerVerification(METHOD, status(counts, results.size()), "NONE", counts, results,
                alignment(results, citedSources, citationsInferred), null, (System.nanoTime() - t0) / 1000, null, null);
    }

    static String status(Map<String, Integer> counts, int total) {
        if (total == 0) return "NOT_APPLICABLE";
        int supported = counts.get("SUPPORTED");
        if (counts.get("CONTRADICTED") > 0) return "CONTRADICTED";
        if (supported == total) return "VERIFIED";
        if (supported + counts.get("PARTIALLY_SUPPORTED") == 0) return "UNVERIFIED";
        return "PARTIALLY_VERIFIED";
    }

    private ClaimResult check(Claim c, List<Unit> units, Weights w, Collection<String> cited) {
        TextFeatures cf = TextFeatures.of(c.text());
        if (cf.terms().isEmpty() && cf.quantities().isEmpty()) {
            return result(c, Outcome.UNVERIFIABLE, 0, "LOW", List.of(), "Too general to check against the evidence.", null);
        }
        if (units.isEmpty()) {
            return result(c, Outcome.UNVERIFIABLE, 0, "LOW", List.of(), "No retrieved evidence to check this against.", null);
        }
        List<Match> matches = new ArrayList<>();
        for (Unit u : units) {
            matches.add(match(cf, u, w));
        }
        matches.sort((a, b) -> Double.compare(b.coverage(), a.coverage()));

        List<Match> supports = matches.stream().filter(m -> supports(m, cf)).toList();
        List<Match> contradictions = matches.stream().filter(m -> m.headingOk() && m.coverage() >= props.getContradictionCoverage()
                && (m.quantityConflict() || m.polarityConflict() || m.boundConflict())).toList();

        if (!supports.isEmpty()) {
            Match best = supports.get(0);
            for (Match x : contradictions) {
                if (!x.unit().chunk().sourceFile().equals(best.unit().chunk().sourceFile())
                        && x.coverage() >= best.coverage() - 0.1) {
                    return result(c, Outcome.UNVERIFIABLE, round(best.coverage()), "LOW",
                            List.of(evidence(best.unit(), "SUPPORTS"), evidence(x.unit(), "CONTRADICTS")),
                            "The sources disagree: " + best.unit().chunk().sourceFile() + " supports this, but "
                                    + x.unit().chunk().sourceFile() + " " + x.conflictDetail() + ".", null);
                }
            }
            String weaker = weakening(cf, best.unit().features());
            if (weaker != null) {
                return result(c, Outcome.PARTIALLY_SUPPORTED, round(best.coverage()), "LOW",
                        List.of(evidence(best.unit(), "SUPPORTS")), weaker, cited.contains(best.unit().chunk().sourceFile()));
            }
            String confidence = best.coverage() >= 0.9 && (best.quantityMatches() > 0 || cf.terms().size() >= 3) ? "HIGH" : "MEDIUM";
            return result(c, Outcome.SUPPORTED, round(best.coverage()), confidence, List.of(evidence(best.unit(), "SUPPORTS")),
                    null, cited.contains(best.unit().chunk().sourceFile()));
        }
        // two sentences together (a claim that combines two clauses of the evidence)
        ClaimResult combined = combined(c, cf, matches, w, cited);
        if (combined != null && contradictions.isEmpty()) {
            return combined;
        }
        if (!contradictions.isEmpty()) {
            Match x = contradictions.get(0);
            return result(c, Outcome.CONTRADICTED, round(x.coverage()), x.quantityConflict() || x.boundConflict() ? "HIGH" : "MEDIUM",
                    List.of(evidence(x.unit(), "CONTRADICTS")),
                    "The evidence " + x.conflictDetail() + ".", null);
        }
        Match best = matches.get(0);
        if (best.headingOk() && best.coverage() >= props.getPartialCoverage() && best.quantityMissing()) {
            return result(c, Outcome.UNSUPPORTED, round(best.coverage()), "MEDIUM", List.of(evidence(best.unit(), "RELATED")),
                    "The topic matches, but a number in this statement does not appear in the evidence.", null);
        }
        if (best.headingOk() && best.coverage() >= props.getPartialCoverage() && !best.polarityConflict()) {
            String why = best.unknownTerm() != null
                    ? "The evidence matches in part but does not mention \"" + best.unknownTerm() + "\"."
                    : "Only part of the statement appears in the evidence.";
            if (best.unknownTerm() == null && (cf.exception() || best.unit().features().exception())) {
                why = "The evidence contains an exception or condition; this statement could not be confirmed against it.";
            }
            return result(c, Outcome.PARTIALLY_SUPPORTED, round(best.coverage()), "LOW", List.of(evidence(best.unit(), "RELATED")), why,
                    cited.contains(best.unit().chunk().sourceFile()));
        }
        List<Evidence> related = best.coverage() >= 0.3 ? List.of(evidence(best.unit(), "RELATED")) : List.of();
        return result(c, Outcome.UNSUPPORTED, round(best.coverage()), "MEDIUM", related,
                related.isEmpty() ? "No retrieved evidence mentions this." : "The closest evidence does not state this.", null);
    }

    private boolean supports(Match m, TextFeatures cf) {
        if (!m.headingOk() || m.coverage() < props.getSupportCoverage() || m.quantityConflict() || m.quantityMissing()
                || m.polarityConflict() || m.boundConflict()) {
            return false;
        }
        // Any difference in negation blocks support, even where it is not reported as a contradiction (a claim
        // with its own condition, "reimbursable if an exception applies" against "not reimbursable unless ...").
        if (cf.negated() != m.unit().features().negated()) {
            return false;
        }
        // A word the knowledge base never uses (a new scope or fact: "interns", "dental") that the evidence lacks.
        if (m.unknownTerm() != null) {
            return false;
        }
        // A claim with very few content words needs a number to anchor it.
        return cf.terms().size() >= 2 || m.quantityMatches() > 0;
    }

    /** Support by the union of two evidence sentences, each contributing, none conflicting. */
    private ClaimResult combined(Claim c, TextFeatures cf, List<Match> matches, Weights w, Collection<String> cited) {
        List<Match> top = matches.stream().filter(m -> !m.quantityConflict() && !m.polarityConflict() && !m.boundConflict()
                && m.coverage() >= 0.25).limit(4).toList();
        for (int i = 0; i < top.size(); i++) {
            for (int j = i + 1; j < top.size(); j++) {
                Unit a = top.get(i).unit();
                Unit b = top.get(j).unit();
                Set<String> terms = new HashSet<>(a.features().terms());
                terms.addAll(b.features().terms());
                List<Quantity> qs = new ArrayList<>(a.features().quantities());
                qs.addAll(b.features().quantities());
                double cov = coverage(cf.terms(), terms, w);
                boolean headingOk = headingOk(cf.terms(), terms, w);
                boolean allQuantities = cf.quantities().stream().allMatch(q -> qs.stream().anyMatch(e -> sameQuantity(q, e)));
                if (headingOk && allQuantities && cov >= props.getSupportCoverage() && cf.terms().size() >= 3
                        && unknownTerm(cf.terms(), terms, w) == null
                        && a.features().negated() == cf.negated() && b.features().negated() == cf.negated()) {
                    boolean citedAny = cited.contains(a.chunk().sourceFile()) || cited.contains(b.chunk().sourceFile());
                    return result(c, Outcome.SUPPORTED, round(cov - 0.05), "MEDIUM",
                            List.of(evidence(a, "SUPPORTS"), evidence(b, "SUPPORTS")),
                            "Supported by two evidence passages together.", citedAny);
                }
            }
        }
        return null;
    }

    private Match match(TextFeatures claim, Unit u, Weights w) {
        TextFeatures ev = u.features();
        double cov = coverage(claim.terms(), ev.terms(), w);
        boolean headingOk = headingOk(claim.terms(), ev.terms(), w);
        int matched = 0;
        boolean conflict = false;
        boolean missing = false;
        boolean bound = false;
        String detail = null;
        for (Quantity q : claim.quantities()) {
            Quantity same = ev.quantities().stream().filter(e -> sameQuantity(q, e)).findFirst().orElse(null);
            if (same != null) {
                matched++;
                if (q.bound() == Bound.AT_LEAST && same.bound() == Bound.UP_TO || q.bound() == Bound.UP_TO && same.bound() == Bound.AT_LEAST) {
                    bound = true;
                    detail = "gives " + describe(same) + ", not " + describe(q);
                }
                continue;
            }
            // a rival: the same dimension (money, duration, clock time, percent) with a different value, unit or rate
            Quantity rival = ev.quantities().stream().filter(e -> q.unit() != null
                    && java.util.Objects.equals(TextFeatures.dimension(q.unit()), TextFeatures.dimension(e.unit()))
                    && !sameQuantity(q, e)).findFirst().orElse(null);
            if (rival != null) {
                conflict = true;
                detail = "states " + describe(rival) + ", not " + describe(q);
            } else {
                missing = true;
            }
        }
        // A negation difference is a conflict unless the claim states its own condition ("can be reimbursed if a
        // documented exception applies" against "not reimbursable unless ..."); that case is left unconfirmed.
        boolean polarity = claim.negated() != ev.negated() && !claim.conditional() && !claim.exception();
        if (polarity && detail == null) {
            detail = ev.negated() ? "states the opposite (it is negated)" : "does not contain the negation in this statement";
        }
        String antonym = antonym(claim.words(), ev.words());
        if (antonym != null) {
            polarity = true;
            detail = detail == null ? "says \"" + antonym + "\"" : detail;
        }
        return new Match(u, cov, headingOk, matched, conflict, missing, polarity, bound, detail,
                unknownTerm(claim.terms(), ev.terms(), w));
    }

    /** Opposite pairs: the claim uses one word where the evidence uses the other. */
    private static final String[][] ANTONYMS = {
            {"including", "excluding"}, {"includes", "excludes"}, {"before", "after"}, {"mandatory", "optional"},
            {"required", "optional"}, {"domestic", "international"}, {"paid", "unpaid"}, {"maximum", "minimum"},
            {"internal", "external"}, {"approved", "unapproved"}, {"permitted", "prohibited"}};

    static String antonym(Set<String> claimWords, Set<String> evidenceWords) {
        for (String[] pair : ANTONYMS) {
            for (int i = 0; i < 2; i++) {
                String mine = pair[i];
                String theirs = pair[1 - i];
                if (claimWords.contains(mine) && !claimWords.contains(theirs) && evidenceWords.contains(theirs)
                        && !evidenceWords.contains(mine)) {
                    return theirs;
                }
            }
        }
        return null;
    }

    /** Same value; units agree when both are stated; rates agree when both are stated. */
    static boolean sameQuantity(Quantity claim, Quantity ev) {
        if (!claim.value().equals(ev.value())) {
            return false;
        }
        if (claim.unit() != null && ev.unit() != null && !claim.unit().equals(ev.unit())) {
            return false;
        }
        if (claim.qualifier() != null && ev.qualifier() != null && !dayKind(claim.qualifier()).equals(dayKind(ev.qualifier()))) {
            return false;   // "10 business days" is not "10 calendar days"
        }
        return claim.per() == null || ev.per() == null || claim.per().equals(ev.per());
    }

    /** "working" and "business" days are the same kind; "calendar" days are not. */
    private static String dayKind(String qualifier) {
        return "working".equals(qualifier) ? "business" : qualifier;
    }

    /** Why a lexically supported claim is still only partially supported, or null. */
    private static String weakening(TextFeatures claim, TextFeatures ev) {
        if (claim.obligation() && !ev.obligation()) {
            return "The statement says this is required; the source states it less strongly (for example \"should\" or \"may\").";
        }
        if (claim.universal() && ev.qualified()) {
            return "The statement is absolute, but the source attaches conditions or limits.";
        }
        if (claim.exception() != ev.exception() && (claim.exception() || ev.exception())) {
            return "The source contains an exception that the statement does not reflect.";
        }
        return null;
    }

    private static double coverage(Set<String> claimTerms, Set<String> evidenceTerms, Weights w) {
        if (claimTerms.isEmpty()) {
            return 1.0;
        }
        double total = 0;
        double found = 0;
        for (String t : claimTerms) {
            double weight = w.idf().getOrDefault(t, w.defaultIdf());
            total += weight;
            if (evidenceTerms.contains(t)) {
                found += weight;
            }
        }
        return total == 0 ? 0 : found / total;
    }

    /** A claim term that no chunk of the knowledge base contains and the evidence lacks, or null. */
    private static String unknownTerm(Set<String> claimTerms, Set<String> evidenceTerms, Weights w) {
        for (String t : claimTerms) {
            if (!w.idf().containsKey(t) && !evidenceTerms.contains(t)) {
                return t;
            }
        }
        return null;
    }

    /** Every topic word of the claim (a section-heading word of the knowledge base) appears in the evidence. */
    private static boolean headingOk(Set<String> claimTerms, Set<String> evidenceTerms, Weights w) {
        for (String t : claimTerms) {
            if (w.headingTerms().contains(t) && !evidenceTerms.contains(t)) {
                return false;
            }
        }
        return true;
    }

    private static CitationAlignment alignment(List<ClaimResult> results, Collection<String> cited, boolean inferred) {
        Set<String> supporting = new LinkedHashSet<>();
        for (ClaimResult r : results) {
            if (r.outcome() == Outcome.SUPPORTED || r.outcome() == Outcome.PARTIALLY_SUPPORTED) {
                r.evidence().stream().filter(e -> !"CONTRADICTS".equals(e.relation())).forEach(e -> supporting.add(e.source()));
            }
        }
        List<String> citedList = List.copyOf(new LinkedHashSet<>(cited));
        List<String> withoutSupport = citedList.stream().filter(s -> !supporting.contains(s)).toList();
        List<String> notCited = supporting.stream().filter(s -> !cited.contains(s)).toList();
        return new CitationAlignment(citedList, inferred, withoutSupport, notCited);
    }

    private List<Unit> units(List<IndexedChunk> chunks, Weights w) {
        List<Unit> units = new ArrayList<>();
        for (IndexedChunk c : chunks == null ? List.<IndexedChunk>of() : chunks) {
            Set<String> heading = c.section() == null ? Set.of() : TextFeatures.of(c.section()).terms();
            for (String sentence : c.content().split("(?<=[.!?])\\s+(?=[A-Z0-9])")) {
                if (sentence.isBlank()) continue;
                String withHeading = c.section() == null ? sentence : c.section() + ": " + sentence;
                units.add(new Unit(c, sentence.strip(), TextFeatures.of(withHeading), heading));
            }
        }
        return units;
    }

    /** Recomputed when the index changes size (re-index); 33 chunks take well under a millisecond. */
    Weights weights() {
        List<IndexedChunk> all = vectorStore.all();
        Weights cached = weights;
        if (cached != null && cached.size() == all.size()) {
            return cached;
        }
        Map<String, Integer> df = new HashMap<>();
        Set<String> headings = new HashSet<>();
        for (IndexedChunk c : all) {
            String full = c.section() == null ? c.content() : c.section() + ": " + c.content();
            for (String t : TextFeatures.of(full).terms()) {
                df.merge(t, 1, Integer::sum);
            }
            if (c.section() != null) {
                headings.addAll(TextFeatures.of(c.section()).terms());
            }
        }
        int n = Math.max(1, all.size());
        Map<String, Double> idf = new HashMap<>();
        df.forEach((t, d) -> idf.put(t, Math.log(1.0 + (double) n / d)));
        Weights fresh = new Weights(all.size(), idf, Math.log(1.0 + n), Set.copyOf(headings));
        weights = fresh;
        return fresh;
    }

    private static Evidence evidence(Unit u, String relation) {
        return new Evidence(u.chunk().sourceFile(), u.chunk().section(), u.chunk().id(), u.excerpt(), relation);
    }

    private static ClaimResult result(Claim c, Outcome o, double strength, String confidence, List<Evidence> evidence,
                                      String explanation, Boolean cited) {
        return new ClaimResult(c.index(), c.text(), c.sentence(), o, strength, confidence, evidence, explanation, cited);
    }

    private static String describe(Quantity q) {
        String v = q.value();
        String unit = q.unit() == null ? "" : switch (q.unit()) {
            case "inr" -> "";
            case "time" -> "";
            default -> " " + (q.qualifier() == null ? "" : q.qualifier() + " ") + q.unit() + (v.equals("1") ? "" : "s");
        };
        String prefix = "inr".equals(q.unit()) ? "INR " : "";
        String bound = q.bound() == Bound.UP_TO ? "up to " : q.bound() == Bound.AT_LEAST ? "at least " : "";
        return "\"" + bound + prefix + v + unit + (q.per() == null ? "" : " per " + q.per()) + "\"";
    }

    private static double round(double v) {
        return Math.round(Math.max(0, Math.min(1, v)) * 100) / 100.0;
    }
}
