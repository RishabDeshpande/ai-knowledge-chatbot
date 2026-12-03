package com.company.chatbot.evaluation;

import com.company.chatbot.chat.ChatRequest;
import com.company.chatbot.chat.ChatResponse;
import com.company.chatbot.chat.ChatService;
import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.conversation.Conversation;
import com.company.chatbot.conversation.ConversationService;
import com.company.chatbot.evaluation.CaseScoring.Grade;
import com.company.chatbot.evaluation.CaseScoring.RetrievalScore;
import com.company.chatbot.evaluation.EvalDataset.EvalCase;
import com.company.chatbot.evaluation.EvalDataset.EvidenceRef;
import com.company.chatbot.evaluation.EvalDataset.Split;
import com.company.chatbot.llm.LlmClient;
import com.company.chatbot.rag.KnowledgeBaseService;
import com.company.chatbot.rag.PipelineSettings;
import com.company.chatbot.rag.RetrievalResult;
import com.company.chatbot.rag.VectorStore;
import com.company.chatbot.token.CostCalculator;
import com.company.chatbot.web.AdminGuard;
import com.company.chatbot.verification.AnswerVerification;
import com.company.chatbot.web.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Continuous RAG evaluation. Runs the dataset through the production pipeline itself: retrieval via
 * {@link ChatService#retrieve} and, in FULL mode, generation via {@link ChatService#chat}, so nothing about retrieval,
 * prompting or answer parsing is re-implemented here. Runs execute one at a time on a single background thread and
 * are persisted case by case. Nothing runs automatically.
 */
@Service
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);

    /** Owner of the temporary conversations used by FULL runs (deleted after each case) and of their usage records. */
    public static final String EVAL_USER = "evaluation";
    static final int MAX_RATE_LIMIT_ATTEMPTS = 8;
    private static final Pattern RETRY_AFTER = Pattern.compile("retry after (\\d+) s");
    private static final Pattern LABEL = Pattern.compile("^[\\p{L}\\p{N} ._:/()#+-]{0,100}$");

    public enum Mode { RETRIEVAL, FULL }

    public record StartRequest(String mode, String split, String label, String pipelineMode, Integer maxCases, Boolean allowLive) { }

    public record RunSummary(String id, String label, String status, String mode, String split, String pipelineMode,
                             boolean live, String provider, String model, String datasetName, String datasetVersion,
                             String datasetSha256, int caseCount, int completedCases, int llmCalls, long totalTokens,
                             double totalCost, String createdAt, String finishedAt, String error, RunMetrics metrics) { }

    public record CaseView(String caseId, String category, String split, String behavior, String outcome,
                           String failureStage, List<String> reasons, List<String> turns, Map<String, Object> expectations,
                           String answer, String responseStatus, List<String> sources, boolean gateAbstained,
                           Boolean abstained, Integer firstRelevantRank, Double reciprocalRank, Double contextRecall,
                           Map<Integer, Double> recallAtK, Double factScore, Map<String, Object> checks,
                           List<Map<String, Object>> retrieval, long latencyMs, int llmCalls, int totalTokens,
                           double estimatedCost, String verificationStatus, Map<String, Object> verification) { }

    public record RunDetail(RunSummary run, Map<String, Object> config, List<CaseView> results) { }

    public record SweepRow(double minSimilarity, boolean current, int answerableCases, int answerableKept,
                           int answerableBlocked, int abstainCases, int abstainBlocked, Double answerableKeptRate,
                           Double abstainBlockedRate) { }

    public record SweepResult(String split, int cases, String note, List<SweepRow> rows) { }

    private final EvalDatasetLoader datasets;
    private final ChatService chat;
    private final ConversationService conversations;
    private final VectorStore vectorStore;
    private final KnowledgeBaseService knowledgeBase;
    private final AiProperties ai;
    private final LlmClient llm;
    private final CostCalculator costs;
    private final EvaluationProperties props;
    private final EvalRunRepository runs;
    private final EvalResultRepository results;
    private final AdminGuard adminGuard;
    private final ObjectMapper json;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rag-evaluation");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** Replaceable in tests. */
    LongConsumer sleeper = ms -> {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Evaluation interrupted", e);
        }
    };

    private com.company.chatbot.verification.VerificationProperties verification;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setVerification(com.company.chatbot.verification.VerificationProperties verification) {
        this.verification = verification;
    }

    public EvaluationService(EvalDatasetLoader datasets, ChatService chat, ConversationService conversations,
                             VectorStore vectorStore, KnowledgeBaseService knowledgeBase, AiProperties ai, LlmClient llm,
                             CostCalculator costs, EvaluationProperties props, EvalRunRepository runs,
                             EvalResultRepository results, AdminGuard adminGuard, ObjectMapper json) {
        this.datasets = datasets;
        this.chat = chat;
        this.conversations = conversations;
        this.vectorStore = vectorStore;
        this.knowledgeBase = knowledgeBase;
        this.ai = ai;
        this.llm = llm;
        this.costs = costs;
        this.props = props;
        this.runs = runs;
        this.results = results;
        this.adminGuard = adminGuard;
        this.json = json;
    }

    /** A run cannot survive a restart: mark any left RUNNING (crash, redeploy) as INTERRUPTED. */
    @EventListener(ApplicationReadyEvent.class)
    public void markInterruptedRuns() {
        if (!running.get()) {
            int n = runs.updateStatus(EvalRun.RUNNING, EvalRun.INTERRUPTED, "The application stopped while the run was in progress");
            if (n > 0) {
                log.info("Marked {} unfinished evaluation run(s) as INTERRUPTED", n);
            }
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    // ---------------------------------------------------------------- starting a run

    public RunSummary start(StartRequest req) {
        StartRequest r = req == null ? new StartRequest(null, null, null, null, null, null) : req;
        Mode mode = parse(Mode.class, r.mode(), Mode.RETRIEVAL, "mode", "RETRIEVAL or FULL");
        Split split = "ALL".equalsIgnoreCase(r.split()) || r.split() == null || r.split().isBlank() ? null
                : parse(Split.class, r.split(), null, "split", "ALL, CALIBRATION or HELD_OUT");
        PipelineMode pipelineMode = parse(PipelineMode.class, r.pipelineMode(), ai.getMode(), "pipelineMode", "OPTIMIZED or BASELINE");
        String label = r.label() == null ? null : r.label().strip();
        if (label != null && !LABEL.matcher(label).matches()) {
            throw validation("label must be at most 100 letters, digits, spaces or ._:/()#+-");
        }
        EvalDataset dataset = runnableDataset();
        List<EvalCase> cases = dataset.cases(split);
        if (r.maxCases() != null) {
            if (r.maxCases() < 1 || r.maxCases() > props.getMaxCasesPerRun()) {
                throw validation("maxCases must be between 1 and " + props.getMaxCasesPerRun());
            }
            cases = cases.subList(0, Math.min(cases.size(), r.maxCases()));
        }
        if (cases.isEmpty()) {
            throw validation("No cases match the requested split");
        }
        PipelineSettings settings = PipelineSettings.of(pipelineMode, ai);
        String model = llm.effectiveModel(ai.getModel());
        boolean live = mode == Mode.FULL && !"local".equals(llm.provider());
        if (mode == Mode.FULL) {
            String problem = llm.configurationProblem();
            if (problem != null) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LLM_NOT_CONFIGURED", problem);
            }
            if (live) {
                checkLiveLimits(cases, settings, model, Boolean.TRUE.equals(r.allowLive()));
            }
        }
        if (!running.compareAndSet(false, true)) {
            throw new ApiException(HttpStatus.CONFLICT, "EVALUATION_RUNNING", "An evaluation run is already in progress");
        }
        try {
            EvalRun run = new EvalRun();
            run.setId(UUID.randomUUID().toString());
            run.setCreatedAt(Instant.now());
            run.setStatus(EvalRun.RUNNING);
            run.setMode(mode.name());
            run.setSplit(split == null ? "ALL" : split.name());
            run.setLabel(label == null || label.isEmpty() ? null : label);
            run.setPipelineMode(pipelineMode.name());
            run.setDatasetName(dataset.name());
            run.setDatasetVersion(dataset.version());
            run.setDatasetSha256(dataset.sha256());
            run.setProvider(mode == Mode.FULL ? llm.provider() : "none");
            run.setModel(mode == Mode.FULL ? model : null);
            run.setLive(live);
            run.setCaseCount(cases.size());
            run.setConfigJson(write(configSnapshot(settings, dataset, mode, model)));
            runs.save(run);
            List<EvalCase> toRun = List.copyOf(cases);
            log.info("Evaluation run {} started: mode={} split={} cases={} live={}", run.getId(), mode, run.getSplit(), cases.size(), live);
            executor.submit(() -> execute(run.getId(), toRun, mode, settings, live));
            return summary(run);
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
    }

    private void checkLiveLimits(List<EvalCase> cases, PipelineSettings settings, String model, boolean allowLive) {
        EvaluationProperties.Live limits = props.getLive();
        if (!limits.isEnabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "LIVE_EVALUATION_DISABLED",
                    "FULL runs with provider '" + llm.provider() + "' call a paid API and are disabled (set EVAL_LIVE_ENABLED=true)");
        }
        if (!adminGuard.enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "LIVE_EVALUATION_REQUIRES_ADMIN_TOKEN",
                    "Live evaluation requires ADMIN_TOKEN to be configured");
        }
        if (!allowLive) {
            throw validation("This FULL run would call the paid provider '" + llm.provider() + "': confirm with allowLive=true");
        }
        if (cases.size() > limits.getMaxCases()) {
            throw validation("Live runs are limited to " + limits.getMaxCases() + " cases (requested " + cases.size() + "); use maxCases or a split");
        }
        int calls = cases.stream().mapToInt(c -> c.turns().size()).sum();
        if (calls > limits.getMaxLlmCalls()) {
            throw validation("These cases need " + calls + " LLM calls; the live limit is " + limits.getMaxLlmCalls());
        }
        if (settings.maxInputTokens() == Integer.MAX_VALUE) {
            throw validation("Live runs need a bounded prompt size: use pipelineMode OPTIMIZED");
        }
        double worstCase = calls * costs.cost(model, settings.maxInputTokens(), settings.maxOutputTokens());
        if (worstCase > limits.getMaxCost()) {
            throw validation(String.format(Locale.ROOT, "Worst-case cost %.4f %s exceeds the live limit %.4f; run fewer cases",
                    worstCase, costs.currency(), limits.getMaxCost()));
        }
    }

    private EvalDataset runnableDataset() {
        EvalDataset dataset = datasets.dataset();
        List<String> problems = new ArrayList<>(dataset.problems());
        problems.addAll(EvalDatasetLoader.problemsAgainstIndex(dataset, vectorStore.all()));
        if (!problems.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "DATASET_INVALID",
                    problems.size() + " dataset problem(s), first: " + problems.get(0));
        }
        return dataset;
    }

    // ---------------------------------------------------------------- execution

    void execute(String runId, List<EvalCase> cases, Mode mode, PipelineSettings settings, boolean live) {
        EvalRun run;
        try {
            run = runs.findById(runId).orElseThrow();
        } catch (RuntimeException e) {
            running.set(false);
            log.warn("Evaluation run {} could not be loaded: {}", runId, e.getClass().getSimpleName());
            return;
        }
        try {
            for (EvalCase c : cases) {
                if (live && (run.getLlmCalls() + c.turns().size() > props.getLive().getMaxLlmCalls()
                        || run.getTotalCost() >= props.getLive().getMaxCost())) {
                    run.setStatus(EvalRun.STOPPED_LIMIT);
                    run.setError("Stopped at the live-run limit (" + run.getLlmCalls() + " LLM calls, cost " + run.getTotalCost() + ")");
                    break;
                }
                EvalResult result = executeCase(runId, c, mode, settings);
                results.save(result);
                run.setCompletedCases(run.getCompletedCases() + 1);
                run.setLlmCalls(run.getLlmCalls() + result.getLlmCalls());
                run.setTotalTokens(run.getTotalTokens() + result.getTotalTokens());
                run.setTotalCost(RunMetrics.round8(run.getTotalCost() + result.getEstimatedCost()));
                runs.save(run);
            }
            if (EvalRun.RUNNING.equals(run.getStatus())) {
                run.setStatus(EvalRun.COMPLETED);
            }
            RunMetrics metrics = RunMetrics.compute(results.findByRunIdOrderByIdAsc(runId), mode == Mode.FULL);
            run.setMetricsJson(write(metrics));
            log.info("Evaluation run {} {}: {} cases, pass rate {}", runId, run.getStatus(), run.getCompletedCases(), metrics.counts().passRate());
        } catch (RuntimeException e) {
            run.setStatus(EvalRun.FAILED);
            run.setError(truncate(e.getClass().getSimpleName() + ": " + e.getMessage(), 500));
            log.warn("Evaluation run {} failed: {}", runId, e.getClass().getSimpleName());
        } finally {
            run.setFinishedAt(Instant.now());
            try {
                runs.save(run);
            } finally {
                running.set(false);
            }
        }
    }

    private EvalResult executeCase(String runId, EvalCase c, Mode mode, PipelineSettings settings) {
        List<String> prior = c.priorTurns();
        long t0 = System.nanoTime();
        RetrievalResult rr = chat.retrieveInConversation(c.question(), prior, settings);   // the same call chat() makes
        long retrievalMs = (System.nanoTime() - t0) / 1_000_000;
        RetrievalScore score = CaseScoring.retrieval(c, rr.candidates(), rr.selected(), recallKs(settings.topK()));

        EvalResult e = base(runId, c, score);
        if (mode == Mode.RETRIEVAL) {
            apply(e, CaseScoring.gradeRetrievalOnly(c, score));
            e.setLatencyMs(retrievalMs);
            return e;
        }
        Conversation conversation = conversations.create(EVAL_USER, "Evaluation " + runId.substring(0, 8) + " " + c.id());
        try {
            ChatResponse response = null;
            for (String turn : c.turns()) {
                response = ask(conversation.getId(), turn, settings.mode());
                if (!"NONE".equals(response.usage().usageSource())) {
                    e.setLlmCalls(e.getLlmCalls() + 1);
                }
                e.setInputTokens(e.getInputTokens() + response.usage().inputTokens());
                e.setOutputTokens(e.getOutputTokens() + response.usage().outputTokens());
                e.setTotalTokens(e.getTotalTokens() + response.usage().totalTokens());
                e.setEstimatedCost(RunMetrics.round8(e.getEstimatedCost() + response.usage().estimatedCost()));
            }
            String evidence = rr.selected().stream().map(s -> s.chunk().promptText()).collect(Collectors.joining("\n"));
            // Generation is graded on the model's answer before the verification policy appended a note or withheld
            // it; the verifier's verdict is then folded in, so generation and verification failures stay distinct.
            AnswerVerification v = response.verification();
            String generated = v != null && v.originalAnswer() != null ? v.originalAnswer() : response.answer();
            String generatedStatus = v != null && v.originalStatus() != null ? v.originalStatus() : response.status();
            List<String> generatedSources = v != null && "WITHHELD".equals(v.action()) && v.citations() != null
                    ? v.citations().cited() : response.sources();
            CaseScoring.Generation g = new CaseScoring.Generation(generated, generatedStatus, generatedSources, evidence);
            CaseScoring.Grade grade = CaseScoring.gradeFull(c, score, g);
            if (v != null) {
                grade = CaseScoring.withVerification(grade, v.status(), v.count(AnswerVerification.Outcome.CONTRADICTED), evidence);
                e.setVerificationStatus(v.status());
                e.setVerificationJson(write(v));
            }
            apply(e, grade);
            e.setAnswer(response.answer());
            e.setResponseStatus(response.status());
            e.setSources(String.join(",", response.sources()));
            e.setLatencyMs(response.latencyMs());
        } catch (ApiException ex) {
            e.setOutcome(CaseScoring.Outcome.ERROR.name());
            e.setFailureStage(CaseScoring.Stage.ERROR.name());
            e.setFailureReasons("LLM_ERROR_" + ex.getCode());
            e.setLatencyMs((System.nanoTime() - t0) / 1_000_000);
        } finally {
            conversations.delete(conversation.getId(), EVAL_USER);
        }
        return e;
    }

    /** Rate limiting (Groq tokens-per-minute) is waited out, as in the optimization experiment; other errors propagate. */
    private ChatResponse ask(String conversationId, String message, PipelineMode mode) {
        for (int attempt = 1; ; attempt++) {
            try {
                return chat.chat(EVAL_USER, new ChatRequest(conversationId, message, mode), false);
            } catch (ApiException e) {
                if (!"LLM_RATE_LIMITED".equals(e.getCode()) || attempt >= MAX_RATE_LIMIT_ATTEMPTS) {
                    throw e;
                }
                Matcher m = RETRY_AFTER.matcher(String.valueOf(e.getMessage()));
                int seconds = m.find() ? Integer.parseInt(m.group(1)) : 10;
                sleeper.accept(Math.min(60, Math.max(seconds, 5)) * 1000L);
            }
        }
    }

    private EvalResult base(String runId, EvalCase c, RetrievalScore score) {
        EvalResult e = new EvalResult();
        e.setRunId(runId);
        e.setCaseId(c.id());
        e.setCategory(c.category().name());
        e.setSplit(c.split().name());
        e.setBehavior(c.behavior().name());
        e.setTurnsJson(write(c.turns()));
        Map<String, Object> expectations = new LinkedHashMap<>();
        expectations.put("evidence", c.evidence().stream().map(g -> g.stream().map(EvidenceRef::key).toList()).toList());
        expectations.put("facts", c.facts());
        expectations.put("forbidden", c.forbidden());
        if (c.notes() != null && !c.notes().isBlank()) expectations.put("notes", c.notes());
        e.setExpectationsJson(write(expectations));
        e.setGateAbstained(score.gateAbstained());
        e.setFirstRelevantRank(score.firstRelevantRank());
        e.setReciprocalRank(score.reciprocalRank());
        e.setContextRecall(score.contextRecall());
        e.setRecallJson(score.recallAtK().isEmpty() ? null : write(score.recallAtK()));
        e.setRetrievalJson(write(score.ranked()));
        e.setCreatedAt(Instant.now());
        return e;
    }

    private void apply(EvalResult e, Grade g) {
        e.setOutcome(g.outcome().name());
        e.setFailureStage(g.stage().name());
        e.setFailureReasons(g.reasons().isEmpty() ? null : String.join(",", g.reasons()));
        e.setAbstained(g.abstained());
        e.setFactScore(g.factScore());
        Map<String, Object> checks = new LinkedHashMap<>();
        if (!g.missingFacts().isEmpty()) checks.put("missingFacts", g.missingFacts());
        if (!g.forbiddenHits().isEmpty()) checks.put("forbiddenHits", g.forbiddenHits());
        if (!g.ungroundedNumbers().isEmpty()) checks.put("ungroundedNumbers", g.ungroundedNumbers());
        if (g.sourcesCited() != null) checks.put("expectedSourcesCited", g.sourcesCited());
        e.setChecksJson(checks.isEmpty() ? null : write(checks));
    }

    List<Integer> recallKs(int topK) {
        return props.getRecallK().stream().map(k -> Math.min(k, topK)).filter(k -> k > 0).distinct().sorted().collect(Collectors.toCollection(ArrayList::new));
    }

    private Map<String, Object> configSnapshot(PipelineSettings s, EvalDataset d, Mode mode, String model) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", mode.name());
        m.put("pipelineMode", s.mode().name());
        m.put("topK", s.topK());
        m.put("minSimilarity", s.minSimilarity());
        m.put("relativeCutoff", s.relativeCutoff());
        m.put("deduplicate", s.deduplicate());
        m.put("dedupJaccard", ai.getRetrieval().getDedupJaccard());
        m.put("dedupSimilarity", ai.getRetrieval().getDedupSimilarity());
        m.put("maxContextChunks", s.maxContextChunks());
        m.put("decomposeCompoundQuestions", ai.getRetrieval().isDecomposeCompoundQuestions());
        if (mode == Mode.FULL) {
            m.put("verificationPolicy", verification == null ? "unknown" : verification.getPolicy().name());
            m.put("verificationMethod", com.company.chatbot.verification.ClaimVerifier.METHOD);
        }
        m.put("maxInputTokens", s.maxInputTokens());
        m.put("maxHistoryTokens", s.maxHistoryTokens());
        m.put("maxOutputTokens", s.maxOutputTokens());
        m.put("promptOverheadTokens", ai.getPromptOverheadTokens());
        m.put("temperature", ai.getTemperature());
        m.put("provider", mode == Mode.FULL ? llm.provider() : "none");
        m.put("model", mode == Mode.FULL ? model : "none");
        m.put("embeddingModel", knowledgeBase.embeddingModel());
        m.put("indexedChunks", vectorStore.size());
        m.put("knowledgeBaseFingerprint", knowledgeBaseFingerprint());
        m.put("datasetVersion", d.version());
        m.put("datasetSha256", d.sha256());
        m.put("recallK", recallKs(s.topK()).toString());
        return m;
    }

    /** SHA-256 over the indexed chunks (document, section, text), independent of file line endings. */
    String knowledgeBaseFingerprint() {
        String all = vectorStore.all().stream()
                .map(c -> c.sourceFile() + "|" + c.section() + "|" + c.content().replace("\r", ""))
                .sorted().collect(Collectors.joining("\n"));
        return EvalDatasetLoader.sha256(all).substring(0, 16);
    }

    // ---------------------------------------------------------------- queries

    public List<RunSummary> list(int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        return runs.findAllByOrderByCreatedAtDesc(PageRequest.of(0, n)).stream().map(this::summary).toList();
    }

    public RunDetail get(String id) {
        EvalRun run = find(id);
        List<CaseView> views = results.findByRunIdOrderByIdAsc(id).stream().map(this::view).toList();
        return new RunDetail(summary(run), readMap(run.getConfigJson()), views);
    }

    public RunComparison.Result compare(String baselineId, String candidateId) {
        EvalRun b = find(baselineId);
        EvalRun c = find(candidateId);
        return RunComparison.compare(b, results.findByRunIdOrderByIdAsc(b.getId()), c,
                results.findByRunIdOrderByIdAsc(c.getId()), props.getRegression());
    }

    public Map<String, Object> datasetInfo(boolean includeCases) {
        EvalDataset d = datasets.dataset();
        List<String> indexProblems = d.valid() ? EvalDatasetLoader.problemsAgainstIndex(d, vectorStore.all()) : List.of();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", d.name());
        m.put("version", d.version());
        m.put("created", d.created());
        m.put("sha256", d.sha256());
        m.put("description", d.description());
        m.put("valid", d.valid() && indexProblems.isEmpty());
        m.put("problems", d.problems());
        m.put("indexProblems", indexProblems);
        m.put("cases", d.cases().size());
        m.put("byCategory", d.countBy(EvalCase::category));
        m.put("bySplit", d.countBy(EvalCase::split));
        m.put("byBehavior", d.countBy(EvalCase::behavior));
        m.put("liveEvaluation", Map.of("provider", llm.provider(), "live", !"local".equals(llm.provider()),
                "enabled", props.getLive().isEnabled(), "maxCases", props.getLive().getMaxCases(),
                "maxLlmCalls", props.getLive().getMaxLlmCalls(), "maxCost", props.getLive().getMaxCost()));
        m.put("running", running.get());
        if (includeCases) {
            m.put("items", d.cases().stream().map(c -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("id", c.id());
                x.put("category", c.category());
                x.put("split", c.split());
                x.put("behavior", c.behavior());
                x.put("turns", c.turns());
                x.put("evidence", c.evidence().stream().map(g -> g.stream().map(EvidenceRef::key).toList()).toList());
                x.put("facts", c.facts());
                x.put("forbidden", c.forbidden());
                return x;
            }).toList());
        }
        return m;
    }

    /**
     * Abstention-gate calibration: for each candidate min-similarity, how many CALIBRATION cases keep their evidence
     * (answerable) and how many are declined before the LLM (should abstain). Held-out cases are never used here.
     */
    public SweepResult thresholdSweep() {
        EvalDataset dataset = runnableDataset();
        List<EvalCase> cases = dataset.cases(Split.CALIBRATION);
        PipelineSettings base = PipelineSettings.of(PipelineMode.OPTIMIZED, ai);
        List<SweepRow> rows = new ArrayList<>();
        List<Double> thresholds = props.getSweepThresholds().stream().distinct().sorted(Comparator.naturalOrder()).toList();
        for (double t : thresholds) {
            PipelineSettings s = new PipelineSettings(base.mode(), base.topK(), t, base.relativeCutoff(), base.deduplicate(),
                    base.maxContextChunks(), base.enforceTokenBudgets(), base.fullHistory(), base.maxInputTokens(),
                    base.maxHistoryTokens(), base.maxOutputTokens());
            int answerable = 0, kept = 0, blocked = 0, abstain = 0, abstainBlocked = 0;
            for (EvalCase c : cases) {
                RetrievalResult rr = chat.retrieveInConversation(c.question(), c.priorTurns(), s);
                RetrievalScore score = CaseScoring.retrieval(c, rr.candidates(), rr.selected(), List.of(s.topK()));
                if (c.expectsAnswer()) {
                    answerable++;
                    if (score.gateAbstained()) blocked++;
                    else if (score.contextRecall() >= 1.0) kept++;
                } else {
                    abstain++;
                    if (score.gateAbstained()) abstainBlocked++;
                }
            }
            rows.add(new SweepRow(t, Math.abs(t - base.minSimilarity()) < 1e-9, answerable, kept, blocked, abstain,
                    abstainBlocked, RunMetrics.rate(kept, answerable), RunMetrics.rate(abstainBlocked, abstain)));
        }
        return new SweepResult(Split.CALIBRATION.name(), cases.size(),
                "CALIBRATION cases only. answerableKept = all evidence reached the prompt; abstainBlocked = declined before the LLM. "
                        + "Insufficient-information questions that pass the gate are left to the model, so abstainBlocked < 1 is expected.",
                rows);
    }

    private EvalRun find(String id) {
        if (id == null || !id.matches("^[0-9a-f-]{36}$")) {
            throw ApiException.notFound("Evaluation run");
        }
        return runs.findById(id).orElseThrow(() -> ApiException.notFound("Evaluation run"));
    }

    private RunSummary summary(EvalRun r) {
        RunMetrics metrics = null;
        if (r.getMetricsJson() != null) {
            try {
                metrics = json.readValue(r.getMetricsJson(), RunMetrics.class);
            } catch (JsonProcessingException e) {
                log.warn("Unreadable metrics for run {}", r.getId());
            }
        }
        return new RunSummary(r.getId(), r.getLabel(), r.getStatus(), r.getMode(), r.getSplit(), r.getPipelineMode(),
                r.isLive(), r.getProvider(), r.getModel(), r.getDatasetName(), r.getDatasetVersion(), r.getDatasetSha256(),
                r.getCaseCount(), r.getCompletedCases(), r.getLlmCalls(), r.getTotalTokens(), r.getTotalCost(),
                r.getCreatedAt() == null ? null : r.getCreatedAt().toString(),
                r.getFinishedAt() == null ? null : r.getFinishedAt().toString(), r.getError(), metrics);
    }

    private CaseView view(EvalResult e) {
        return new CaseView(e.getCaseId(), e.getCategory(), e.getSplit(), e.getBehavior(), e.getOutcome(), e.getFailureStage(),
                RunMetrics.reasons(e), readList(e.getTurnsJson()), readMap(e.getExpectationsJson()), e.getAnswer(),
                e.getResponseStatus(), e.getSources() == null || e.getSources().isBlank() ? List.of() : List.of(e.getSources().split(",")),
                e.isGateAbstained(), e.getAbstained(), e.getFirstRelevantRank(), e.getReciprocalRank(), e.getContextRecall(),
                RunMetrics.recallMap(e), e.getFactScore(), readMap(e.getChecksJson()), readMaps(e.getRetrievalJson()),
                e.getLatencyMs(), e.getLlmCalls(), e.getTotalTokens(), e.getEstimatedCost(), e.getVerificationStatus(),
                e.getVerificationJson() == null ? null : readMap(e.getVerificationJson()));
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> readMap(String s) {
        if (s == null || s.isBlank()) return Map.of();
        try {
            return json.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private List<String> readList(String s) {
        if (s == null || s.isBlank()) return List.of();
        try {
            return json.readValue(s, new TypeReference<List<String>>() { });
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private List<Map<String, Object>> readMaps(String s) {
        if (s == null || s.isBlank()) return List.of();
        try {
            return json.readValue(s, new TypeReference<List<Map<String, Object>>>() { });
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, E fallback, String field, String allowed) {
        if (value == null || value.isBlank()) {
            if (fallback == null) throw validation(field + " is required (" + allowed + ")");
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw validation(field + " must be " + allowed);
        }
    }

    private static ApiException validation(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", message);
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    /** For tests: whether a run is executing. */
    boolean isRunning() {
        return running.get();
    }
}
