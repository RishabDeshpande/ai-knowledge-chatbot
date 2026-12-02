package com.company.chatbot.experiment;

import com.company.chatbot.chat.ChatRequest;
import com.company.chatbot.chat.ChatResponse;
import com.company.chatbot.chat.ChatService;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.conversation.ConversationService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.company.chatbot.web.ApiException;

/**
 * Required optimization experiment: runs the supplied validation questions as ONE multi-turn conversation per mode
 * (so history grows as it would in real use), first in BASELINE then in OPTIMIZED mode, and compares token usage,
 * cost and answer correctness. Daily budgets are bypassed for this admin run; usage is still recorded.
 */
@Service
public class OptimizationExperimentService {

    public static final String EXPERIMENT_USER = "experiment";

    private final ChatService chat;
    private final ConversationService conversations;
    private final ValidationSet validationSet;
    private final AtomicReference<ExperimentReport> latest = new AtomicReference<>();

    public record QuestionResult(int number, String question, String status, boolean correct, boolean sourceCorrect,
                                 List<String> sources, String answer, int inputTokens, int contextTokens,
                                 int historyTokens, int outputTokens, int totalTokens, double estimatedCost,
                                 int chunksUsed, String usageSource) { }

    public record ModeResult(String mode, int requests, int llmCalls, double avgInputTokens, double avgOutputTokens,
                             double avgTotalTokens, double avgContextTokens, double avgHistoryTokens,
                             double avgCostPerRequest, long totalTokens, double totalCost, int correctAnswers,
                             int correctNotFound, int expectedNotFound, String usageSource,
                             List<QuestionResult> questions) { }

    public record Comparison(double inputTokenReductionPct, double outputTokenReductionPct,
                             double totalTokenReductionPct, double costReductionPct) { }

    public record ExperimentReport(String provider, String model, Instant ranAt, ModeResult baseline,
                                   ModeResult optimized, Comparison comparison) { }

    public OptimizationExperimentService(ChatService chat, ConversationService conversations, ValidationSet validationSet) {
        this.chat = chat;
        this.conversations = conversations;
        this.validationSet = validationSet;
    }

    public synchronized ExperimentReport run() {
        List<ValidationSet.ValidationQuestion> questions = validationSet.questions();
        ModeResult baseline = runMode(PipelineMode.BASELINE, questions);
        ModeResult optimized = runMode(PipelineMode.OPTIMIZED, questions);
        Comparison cmp = new Comparison(
                reduction(baseline.avgInputTokens(), optimized.avgInputTokens()),
                reduction(baseline.avgOutputTokens(), optimized.avgOutputTokens()),
                reduction(baseline.avgTotalTokens(), optimized.avgTotalTokens()),
                reduction(baseline.avgCostPerRequest(), optimized.avgCostPerRequest()));
        ExperimentReport report = new ExperimentReport(lastProvider, lastModel, Instant.now(), baseline, optimized, cmp);
        latest.set(report);
        return report;
    }

    private volatile String lastProvider = "";
    private volatile String lastModel = "";

    public ExperimentReport latest() {
        return latest.get();
    }

    private ModeResult runMode(PipelineMode mode, List<ValidationSet.ValidationQuestion> questions) {
        String conversationId = conversations.create(EXPERIMENT_USER, "Optimization experiment - " + mode).getId();
        List<QuestionResult> rows = new ArrayList<>();
        String usageSource = "NONE";
        for (ValidationSet.ValidationQuestion q : questions) {
            ChatResponse r = askWithProviderBackoff(new ChatRequest(conversationId, q.question(), mode));
            lastProvider = r.provider();
            lastModel = r.model();
            if (!"NONE".equals(r.usage().usageSource())) {
                usageSource = r.usage().usageSource();
            }
            rows.add(new QuestionResult(q.number(), q.question(), r.status(), q.isCorrect(r.status(), r.answer(), r.sources()),
                    q.sourceCorrect(r.sources()), r.sources(), r.answer(), r.usage().inputTokens(),
                    r.usage().breakdown().contextTokens(), r.usage().breakdown().historyTokens(), r.usage().outputTokens(),
                    r.usage().totalTokens(), r.usage().estimatedCost(), r.retrieval() == null ? 0 : r.retrieval().chunksUsed(),
                    r.usage().usageSource()));
        }
        int n = rows.size();
        return new ModeResult(mode.name(), n, (int) rows.stream().filter(r -> !"NONE".equals(r.usageSource())).count(),
                avg(rows, QuestionResult::inputTokens), avg(rows, QuestionResult::outputTokens),
                avg(rows, QuestionResult::totalTokens), avg(rows, QuestionResult::contextTokens),
                avg(rows, QuestionResult::historyTokens),
                n == 0 ? 0 : round(rows.stream().mapToDouble(QuestionResult::estimatedCost).sum() / n, 8),
                rows.stream().mapToLong(QuestionResult::totalTokens).sum(),
                round(rows.stream().mapToDouble(QuestionResult::estimatedCost).sum(), 8),
                (int) rows.stream().filter(QuestionResult::correct).count(),
                (int) rows.stream().filter(r -> r.correct() && "NOT_FOUND".equals(r.status())).count(),
                (int) questions.stream().filter(ValidationSet.ValidationQuestion::expectNotFound).count(),
                usageSource, rows);
    }

    /**
     * The experiment is a batch job: when the LLM provider rate-limits (e.g. Groq's tokens-per-minute limit), wait and
     * retry instead of aborting. Failed attempts are recorded as ERROR usage rows with zero tokens.
     */
    private ChatResponse askWithProviderBackoff(ChatRequest request) {
        for (int attempt = 1; ; attempt++) {
            try {
                return chat.chat(EXPERIMENT_USER, request, false);
            } catch (ApiException e) {
                if (!"LLM_RATE_LIMITED".equals(e.getCode()) || attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                Matcher m = RETRY_AFTER.matcher(String.valueOf(e.getMessage()));
                int seconds = m.find() ? Integer.parseInt(m.group(1)) : 10;
                sleeper.accept(Math.min(60, Math.max(seconds, 5)) * 1000L);
            }
        }
    }

    static final int MAX_ATTEMPTS = 8;
    private static final Pattern RETRY_AFTER = Pattern.compile("retry after (\\d+) s");
    /** Replaceable in tests. */
    java.util.function.LongConsumer sleeper = ms -> {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Experiment interrupted", ie);
        }
    };

    private static double avg(List<QuestionResult> rows, java.util.function.ToIntFunction<QuestionResult> f) {
        return rows.isEmpty() ? 0 : round(rows.stream().mapToInt(f).average().orElse(0), 1);
    }

    private static double reduction(double before, double after) {
        return before == 0 ? 0 : round((before - after) / before * 100.0, 1);
    }

    private static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }
}
