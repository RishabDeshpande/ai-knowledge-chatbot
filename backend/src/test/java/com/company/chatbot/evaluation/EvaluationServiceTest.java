package com.company.chatbot.evaluation;

import com.company.chatbot.chat.ChatRequest;
import com.company.chatbot.chat.ChatResponse;
import com.company.chatbot.chat.ChatService;
import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.conversation.Conversation;
import com.company.chatbot.conversation.ConversationService;
import com.company.chatbot.llm.LlmClient;
import com.company.chatbot.rag.IndexedChunk;
import com.company.chatbot.rag.KnowledgeBaseService;
import com.company.chatbot.rag.PipelineSettings;
import com.company.chatbot.rag.RetrievalResult;
import com.company.chatbot.rag.ScoredChunk;
import com.company.chatbot.rag.VectorStore;
import com.company.chatbot.token.CostCalculator;
import com.company.chatbot.web.AdminGuard;
import com.company.chatbot.web.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.company.chatbot.evaluation.EvalDatasetLoaderTest.chunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Live-run safeguards, rate-limit handling and failure handling, with every collaborator mocked:
 * no LLM (paid or local) is called.
 */
class EvaluationServiceTest {

    private static final String CASES = "{\"name\":\"t\",\"version\":\"1.0.0\",\"cases\":["
            + c("SF-01") + "," + c("SF-02") + "," + c("SF-03") + "]}";

    private static String c(String id) {
        return "{\"id\":\"" + id + "\",\"category\":\"SINGLE_FACT\",\"split\":\"HELD_OUT\",\"behavior\":\"ANSWER\","
                + "\"turns\":[\"How many days?\"],\"evidence\":[[\"A.txt#S\"]],\"facts\":[[\"24\"]]}";
    }

    private final ChatService chat = mock(ChatService.class);
    private final ConversationService conversations = mock(ConversationService.class);
    private final VectorStore vectorStore = mock(VectorStore.class);
    private final LlmClient llm = mock(LlmClient.class);
    private final CostCalculator costs = mock(CostCalculator.class);
    private final EvalRunRepository runs = mock(EvalRunRepository.class);
    private final EvalResultRepository results = mock(EvalResultRepository.class);
    private final AdminGuard adminGuard = mock(AdminGuard.class);
    private final EvaluationProperties props = new EvaluationProperties();
    private final AiProperties ai = new AiProperties();
    private final List<EvalResult> saved = new ArrayList<>();
    private final List<Long> sleeps = new ArrayList<>();
    private EvaluationService service;
    private EvalDataset dataset;

    @BeforeEach
    void setUp() {
        ObjectMapper json = new ObjectMapper();
        EvalDatasetLoader real = new EvalDatasetLoader(props, json);
        dataset = real.load(CASES);
        EvalDatasetLoader loader = mock(EvalDatasetLoader.class);
        when(loader.dataset()).thenReturn(dataset);
        ScoredChunk sc = new ScoredChunk(new IndexedChunk("A.txt#S", "A.txt", "A", "S", 0, "Employees receive 24 days.", 6,
                new float[]{1f}, Set.of()), 0.8);
        when(vectorStore.all()).thenReturn(List.of(sc.chunk()));
        when(chat.retrieveInConversation(anyString(), any(), any())).thenReturn(new RetrievalResult("q", List.of(sc), List.of(sc), 0, 0, 0));
        when(llm.provider()).thenReturn("groq");
        when(llm.effectiveModel(any())).thenReturn("openai/gpt-oss-120b");
        when(costs.cost(anyString(), anyLong(), anyLong())).thenReturn(0.001);
        when(costs.currency()).thenReturn("USD");
        when(conversations.create(anyString(), anyString())).thenAnswer(i -> new Conversation("conv-" + saved.size(), "evaluation", "t"));
        when(results.save(any())).thenAnswer(i -> {
            saved.add(i.getArgument(0));
            return i.getArgument(0);
        });
        when(results.findByRunIdOrderByIdAsc(anyString())).thenAnswer(i -> List.copyOf(saved));
        when(runs.save(any())).thenAnswer(i -> i.getArgument(0));
        service = new EvaluationService(loader, chat, conversations, vectorStore, mock(KnowledgeBaseService.class), ai, llm,
                costs, props, runs, results, adminGuard, json);
        service.sleeper = sleeps::add;
    }

    private static EvaluationService.StartRequest full(Boolean allowLive, Integer maxCases) {
        return new EvaluationService.StartRequest("FULL", null, null, null, maxCases, allowLive);
    }

    private void assertRefused(EvaluationService.StartRequest r, HttpStatus status, String code, String text) {
        assertThatThrownBy(() -> service.start(r)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getCode()).isEqualTo(code);
            assertThat(e.getMessage()).contains(text);
        });
    }

    @Test
    void liveRunsAreRefusedUnlessEveryGuardIsSatisfied() {
        assertRefused(full(true, null), HttpStatus.FORBIDDEN, "LIVE_EVALUATION_DISABLED", "EVAL_LIVE_ENABLED");

        props.getLive().setEnabled(true);
        assertRefused(full(true, null), HttpStatus.FORBIDDEN, "LIVE_EVALUATION_REQUIRES_ADMIN_TOKEN", "ADMIN_TOKEN");

        when(adminGuard.enabled()).thenReturn(true);
        assertRefused(full(null, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "allowLive=true");

        props.getLive().setMaxCases(2);
        assertRefused(full(true, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "limited to 2 cases");

        props.getLive().setMaxCases(20);
        props.getLive().setMaxLlmCalls(2);
        assertRefused(full(true, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "need 3 LLM calls");

        props.getLive().setMaxLlmCalls(30);
        when(costs.cost(anyString(), anyLong(), anyLong())).thenReturn(0.02);   // worst case 3 x 0.02 = 0.06 > 0.05
        assertRefused(full(true, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Worst-case cost 0.0600");

        assertRefused(new EvaluationService.StartRequest("FULL", null, null, "BASELINE", null, true),
                HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "bounded prompt size");

        when(llm.configurationProblem()).thenReturn("GROQ_API_KEY is not set");
        assertRefused(full(true, null), HttpStatus.SERVICE_UNAVAILABLE, "LLM_NOT_CONFIGURED", "GROQ_API_KEY");

        verify(runs, never()).save(any());
        verify(chat, never()).chat(anyString(), any(), anyBoolean());
    }

    @Test
    void requestValidation() {
        assertRefused(new EvaluationService.StartRequest("FAST", null, null, null, null, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "mode");
        assertRefused(new EvaluationService.StartRequest(null, "TRAIN", null, null, null, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "split");
        assertRefused(new EvaluationService.StartRequest(null, null, null, "TURBO", null, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "pipelineMode");
        assertRefused(new EvaluationService.StartRequest(null, null, "<script>", null, null, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "label");
        assertRefused(new EvaluationService.StartRequest(null, null, null, null, 0, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "maxCases");
        assertRefused(new EvaluationService.StartRequest(null, "CALIBRATION", null, null, null, null), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "No cases");
        when(vectorStore.all()).thenReturn(List.of(chunk("A.txt", "Renamed")));
        assertRefused(null, HttpStatus.UNPROCESSABLE_ENTITY, "DATASET_INVALID", "A.txt#S");
    }

    @Test
    void liveRunStopsAtTheCallLimitAndKeepsItsResults() {
        props.getLive().setMaxLlmCalls(2);
        when(chat.chat(eq("evaluation"), any(ChatRequest.class), eq(false))).thenReturn(response("You get 24 days.", 0.001));
        EvalRun run = newRun();

        service.execute(run.getId(), dataset.cases(), EvaluationService.Mode.FULL, settings(), true);

        assertThat(run.getStatus()).isEqualTo(EvalRun.STOPPED_LIMIT);
        assertThat(run.getCompletedCases()).isEqualTo(2);
        assertThat(run.getLlmCalls()).isEqualTo(2);
        assertThat(run.getTotalTokens()).isEqualTo(240);
        assertThat(run.getTotalCost()).isEqualTo(0.002);
        assertThat(run.getMetricsJson()).contains("\"passed\":2");
        assertThat(run.getFinishedAt()).isNotNull();
        verify(chat, times(2)).chat(anyString(), any(), anyBoolean());
        verify(conversations, times(2)).delete(anyString(), eq("evaluation"));
        assertThat(service.isRunning()).isFalse();
    }

    @Test
    void liveRunStopsAtTheCostLimit() {
        props.getLive().setMaxCost(0.0015);
        when(chat.chat(anyString(), any(), anyBoolean())).thenReturn(response("24", 0.001));
        EvalRun run = newRun();
        service.execute(run.getId(), dataset.cases(), EvaluationService.Mode.FULL, settings(), true);
        assertThat(run.getStatus()).isEqualTo(EvalRun.STOPPED_LIMIT);
        assertThat(run.getCompletedCases()).isEqualTo(2);   // stops once the running total reaches the limit
    }

    @Test
    void rateLimitsAreWaitedOutAndOtherLlmErrorsMarkOnlyThatCase() {
        ApiException limited = new ApiException(HttpStatus.TOO_MANY_REQUESTS, "LLM_RATE_LIMITED", "Rate limited, retry after 7 s");
        ApiException down = new ApiException(HttpStatus.BAD_GATEWAY, "LLM_UNAVAILABLE", "upstream error");
        when(chat.chat(anyString(), any(), anyBoolean()))
                .thenThrow(limited).thenReturn(response("24 days", 0.0))
                .thenThrow(down)
                .thenReturn(response("I could not find that information.", 0.0));
        EvalRun run = newRun();
        service.execute(run.getId(), dataset.cases(), EvaluationService.Mode.FULL, settings(), false);

        assertThat(sleeps).containsExactly(7000L);
        assertThat(run.getStatus()).isEqualTo(EvalRun.COMPLETED);
        assertThat(saved).extracting(EvalResult::getOutcome).containsExactly("PASS", "ERROR", "FAIL");
        assertThat(saved.get(1).getFailureReasons()).isEqualTo("LLM_ERROR_LLM_UNAVAILABLE");
        assertThat(saved.get(2).getFailureReasons()).isEqualTo("GENERATION_FALSE_ABSTAIN");
        verify(conversations, times(3)).delete(anyString(), eq("evaluation"));   // also after the error
    }

    @Test
    void unexpectedFailureMarksTheRunFailedAndReleasesTheLock() {
        when(chat.retrieveInConversation(anyString(), any(), any())).thenThrow(new IllegalStateException("index unavailable"));
        EvalRun run = newRun();
        service.execute(run.getId(), dataset.cases(), EvaluationService.Mode.RETRIEVAL, settings(), false);
        assertThat(run.getStatus()).isEqualTo(EvalRun.FAILED);
        assertThat(run.getError()).isEqualTo("IllegalStateException: index unavailable");
        assertThat(service.isRunning()).isFalse();

        when(runs.findById("missing")).thenReturn(Optional.empty());
        service.execute("missing", dataset.cases(), EvaluationService.Mode.RETRIEVAL, settings(), false);
        assertThat(service.isRunning()).isFalse();
    }

    @Test
    void recallCutoffsNeverExceedTopK() {
        assertThat(service.recallKs(8)).containsExactly(1, 3, 5);
        assertThat(service.recallKs(3)).containsExactly(1, 3);
    }

    private EvalRun newRun() {
        EvalRun run = new EvalRun();
        run.setId("11111111-1111-1111-1111-111111111111");
        run.setStatus(EvalRun.RUNNING);
        when(runs.findById(run.getId())).thenReturn(Optional.of(run));
        return run;
    }

    private PipelineSettings settings() {
        return PipelineSettings.of(PipelineMode.OPTIMIZED, ai);
    }

    private static ChatResponse response(String answer, double cost) {
        boolean notFound = answer.startsWith("I could not find");
        ChatResponse.Usage usage = new ChatResponse.Usage(100, 20, 120, cost, "USD", "ACTUAL", null, 500);
        return new ChatResponse("c", "r", answer, notFound ? List.of() : List.of("A.txt"), notFound ? "NOT_FOUND" : "ANSWERED",
                usage, List.of(), null, null, null, "OPTIMIZED", "groq", "m", 50, "t");
    }
}
