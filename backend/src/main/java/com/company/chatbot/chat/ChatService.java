package com.company.chatbot.chat;

import com.company.chatbot.budget.BudgetDecision;
import com.company.chatbot.budget.BudgetService;
import com.company.chatbot.budget.BudgetStatus;
import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.PipelineMode;
import com.company.chatbot.conversation.ChatMessage;
import com.company.chatbot.conversation.Conversation;
import com.company.chatbot.conversation.ConversationService;
import com.company.chatbot.conversation.MessageRole;
import com.company.chatbot.llm.LlmClient;
import com.company.chatbot.llm.LlmException;
import com.company.chatbot.llm.LlmMessage;
import com.company.chatbot.llm.LlmRequest;
import com.company.chatbot.llm.LlmResponse;
import com.company.chatbot.llm.PromptBuilderConstants;
import com.company.chatbot.memory.ConversationMemoryService;
import com.company.chatbot.memory.MemoryContext;
import com.company.chatbot.rag.IndexedChunk;
import com.company.chatbot.rag.PipelineSettings;
import com.company.chatbot.rag.QueryProcessor;
import com.company.chatbot.rag.RetrievalResult;
import com.company.chatbot.rag.RetrievalService;
import com.company.chatbot.rag.ScoredChunk;
import com.company.chatbot.token.CostCalculator;
import com.company.chatbot.token.TokenCounter;
import com.company.chatbot.usage.RequestStatus;
import com.company.chatbot.usage.UsageRecord;
import com.company.chatbot.usage.UsageService;
import com.company.chatbot.usage.UsageSource;
import com.company.chatbot.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Orchestrates one chat turn:
 * budget check -> query cleanup -> vector search -> filter/dedup -> context & history token budgets ->
 * prompt -> LLM -> source attribution -> token usage & cost -> persistence.
 * (The per-minute rate limit is applied earlier, by {@code RateLimitFilter}.)
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final AiProperties properties;
    private final ConversationService conversations;
    private final ConversationMemoryService memoryService;
    private final QueryProcessor queryProcessor;
    private final RetrievalService retrieval;
    private final PromptBuilder promptBuilder;
    private final LlmClient llm;
    private final TokenCounter tokens;
    private final CostCalculator costs;
    private final BudgetService budgets;
    private final UsageService usage;
    private final AnswerParser parser;

    public ChatService(AiProperties properties, ConversationService conversations, ConversationMemoryService memoryService,
                       QueryProcessor queryProcessor, RetrievalService retrieval, PromptBuilder promptBuilder,
                       LlmClient llm, TokenCounter tokens, CostCalculator costs, BudgetService budgets,
                       UsageService usage, AnswerParser parser) {
        this.properties = properties;
        this.conversations = conversations;
        this.memoryService = memoryService;
        this.queryProcessor = queryProcessor;
        this.retrieval = retrieval;
        this.promptBuilder = promptBuilder;
        this.llm = llm;
        this.tokens = tokens;
        this.costs = costs;
        this.budgets = budgets;
        this.usage = usage;
        this.parser = parser;
    }

    public ChatResponse chat(String userId, ChatRequest request) {
        return chat(userId, request, true);
    }

    /** @param enforceBudget false only for the admin optimization experiment */
    public ChatResponse chat(String userId, ChatRequest request, boolean enforceBudget) {
        long started = System.nanoTime();
        String requestId = UUID.randomUUID().toString();
        PipelineMode mode = request.mode() != null ? request.mode() : properties.getMode();
        PipelineSettings settings = PipelineSettings.of(mode, properties);
        String userText = request.message().strip();

        Conversation conversation = request.conversationId() == null || request.conversationId().isBlank()
                ? conversations.create(userId, null)
                : conversations.get(request.conversationId(), userId);
        String model = llm.effectiveModel(properties.getModel());

        UsageRecord record = new UsageRecord();
        record.setRequestId(requestId);
        record.setUserId(userId);
        record.setConversationId(conversation.getId());
        record.setProvider(llm.provider());
        record.setModel(model);
        record.setMode(mode.name());
        record.setMaxOutputTokens(settings.maxOutputTokens());

        // 1. daily budget (cheap pre-check before any retrieval work)
        if (enforceBudget) {
            BudgetDecision pre = budgets.precheck(userId, settings.maxOutputTokens());
            if (!pre.allowed()) {
                return blocked(conversation, userText, record, pre, settings, started);
            }
        }
        String configProblem = llm.configurationProblem();
        if (configProblem != null) {
            fail(record, started, configProblem);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LLM_NOT_CONFIGURED", configProblem);
        }

        // 2. query processing + retrieval
        List<ChatMessage> history = conversations.messages(conversation.getId());
        String previousQuestion = history.stream().filter(m -> m.getRole() == MessageRole.USER)
                .reduce((a, b) -> b).map(ChatMessage::getContent).orElse(null);
        String question = queryProcessor.cleanup(userText);
        String retrievalQuery = queryProcessor.retrievalQuery(question, previousQuestion);
        RetrievalResult rr = retrieval.retrieve(retrievalQuery, settings);
        List<IndexedChunk> selected = rr.selected().stream().map(ScoredChunk::chunk).toList();
        record.setChunksRetrieved(rr.candidates().size());
        record.setChunksDeduplicated(rr.duplicatesRemoved());

        int systemT = promptBuilder.systemTokens();
        int questionT = promptBuilder.questionTokens(question);
        record.setSystemTokens(systemT);
        record.setQuestionTokens(questionT);

        if (selected.isEmpty()) {
            // Nothing relevant in the knowledge base: answer "not found" without spending LLM tokens.
            return noContext(conversation, userText, record, rr, settings, started, history);
        }

        // 3. token budgets: context has priority over history; total input never exceeds max-input-tokens
        MemoryContext memory;
        List<IndexedChunk> chunks = new ArrayList<>();
        int droppedForBudget = 0;
        if (settings.enforceTokenBudgets()) {
            int fixed = systemT + questionT + properties.getPromptOverheadTokens();
            if (fixed >= settings.maxInputTokens()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INPUT_TOO_LARGE",
                        "The question is too long for the configured max-input-tokens (" + settings.maxInputTokens() + ").");
            }
            int desiredContext = promptBuilder.contextTokens(question, selected);
            int reserveForContext = Math.min(desiredContext, settings.maxInputTokens() - fixed);
            int historyBudget = Math.max(0, Math.min(settings.maxHistoryTokens(),
                    settings.maxInputTokens() - fixed - reserveForContext));
            memory = memoryService.buildWindowed(history, historyBudget);
            int contextBudget = settings.maxInputTokens() - fixed - memory.tokens();
            for (IndexedChunk c : selected) {
                List<IndexedChunk> trial = new ArrayList<>(chunks);
                trial.add(c);
                if (promptBuilder.contextTokens(question, trial) <= contextBudget) {
                    chunks = trial;
                } else {
                    droppedForBudget++;
                }
            }
            if (chunks.isEmpty()) {
                return noContext(conversation, userText, record, rr, settings, started, history);
            }
        } else {
            memory = memoryService.buildFull(history);
            chunks = new ArrayList<>(selected);
        }

        List<LlmMessage> messages = promptBuilder.messages(memory.messages(), question, chunks);
        // local count of the prompt + configured provider framing overhead (see ai.prompt-overhead-tokens)
        int estimatedInput = tokens.countMessages(messages) + properties.getPromptOverheadTokens();
        int contextT = promptBuilder.contextTokens(question, chunks);
        record.setHistoryTokens(memory.tokens());
        record.setContextTokens(contextT);
        record.setEstimatedInputTokens(estimatedInput);
        record.setChunksUsed(chunks.size());
        record.setChunksDroppedForBudget(droppedForBudget);
        record.setHistoryMessagesUsed(memory.recentMessagesUsed());
        record.setHistoryMessagesSummarized(memory.summarizedMessages());
        record.setHistoryMessagesDropped(memory.droppedMessages());

        // 4. precise budget check with the estimated prompt size; caps max output tokens to what is left
        int maxOut = settings.maxOutputTokens();
        if (enforceBudget) {
            BudgetDecision decision = budgets.check(userId, estimatedInput, maxOut, model);
            if (!decision.allowed()) {
                return blocked(conversation, userText, record, decision, settings, started);
            }
            maxOut = decision.maxOutputTokens();
        }
        record.setMaxOutputTokens(maxOut);

        // 5. LLM call
        LlmResponse response;
        try {
            response = llm.complete(new LlmRequest(model, messages, maxOut, properties.getTemperature(), question, chunks));
        } catch (LlmException e) {
            fail(record, started, e.getMessage());
            if (e.getProviderStatus() == 429) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LLM_RATE_LIMITED", e.getMessage());
            }
            throw new ApiException(e.isConfigurationError() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY,
                    "LLM_ERROR", e.getMessage());
        }

        // 6. answer + sources, usage + cost
        String content = response.content() == null ? "" : response.content();
        if (content.isBlank()) {
            // e.g. a reasoning model used the whole output allowance before answering: tokens were billed,
            // so record the provider's actual usage, but do not pretend this is a "not found" answer.
            recordBilledFailure(record, response, model, started,
                    "Empty answer from the model (finish=" + response.finishReason() + ")");
            throw new ApiException(HttpStatus.BAD_GATEWAY, "LLM_EMPTY_ANSWER",
                    "The model returned no answer" + ("length".equals(response.finishReason())
                            ? " because it reached the output-token limit (" + maxOut + "). Try again or raise max-output-tokens."
                            : ". Please try again."));
        }
        if (!response.hasUsage() && tokens.count(content) > maxOut) {
            content = tokens.truncate(content, maxOut); // providers enforce max tokens themselves; local mode is capped here
        }
        AnswerParser.ParsedAnswer parsed = parser.parse(content, chunks);
        int inTok;
        int outTok;
        UsageSource source;
        if (response.hasUsage()) {
            inTok = response.inputTokens();
            outTok = response.outputTokens();
            source = UsageSource.ACTUAL;
        } else {
            inTok = estimatedInput;
            outTok = tokens.count(content);
            source = UsageSource.ESTIMATED;
        }
        double cost = costs.cost(model, inTok, outTok);
        String status = parsed.notFound() ? "NOT_FOUND" : "ANSWERED";

        record.setStatus(RequestStatus.SUCCESS);
        record.setUsageSource(source);
        record.setInputTokens(inTok);
        record.setOutputTokens(outTok);
        record.setTotalTokens(inTok + outTok);
        record.setEstimatedCost(cost);
        record.setProviderRequestId(response.providerRequestId());
        record.setReasoningTokens(response.reasoningTokens());
        record.setLatencyMs(elapsed(started));
        record.setDetail(status + (parsed.sourcesInferred() ? "; sources inferred from context" : "")
                + (response.finishReason() != null ? "; finish=" + response.finishReason() : ""));
        usage.save(record);

        conversations.saveExchange(conversation,
                ChatMessage.user(conversation.getId(), userText, requestId),
                ChatMessage.assistant(conversation.getId(), parsed.answer(), status, parsed.sources(), requestId, inTok, outTok, cost),
                memory.summary());

        if (settings.enforceTokenBudgets() && estimatedInput > settings.maxInputTokens()) {
            log.warn("Estimated input {} exceeded max-input-tokens {}", estimatedInput, settings.maxInputTokens());
        }
        final List<IndexedChunk> usedChunks = chunks;
        List<ChatResponse.Citation> citations = rr.selected().stream()
                .filter(sc -> usedChunks.contains(sc.chunk()) && parsed.sources().contains(sc.chunk().sourceFile()))
                .map(sc -> new ChatResponse.Citation(sc.chunk().sourceFile(), sc.chunk().section(), round(sc.score()),
                        sc.chunk().promptText()))
                .toList();
        return new ChatResponse(conversation.getId(), requestId, parsed.answer(), parsed.sources(), status,
                new ChatResponse.Usage(inTok, outTok, inTok + outTok, cost, costs.currency(), source.name(),
                        new ChatResponse.Breakdown(systemT, questionT, memory.tokens(), contextT, estimatedInput), maxOut,
                        response.reasoningTokens()),
                citations, retrievalInfo(rr, droppedForBudget, chunks.size()), memoryInfo(memory),
                budgetInfo(budgets.status(userId)), mode.name(), llm.provider(), model, record.getLatencyMs(),
                Instant.now().toString());
    }

    private ChatResponse noContext(Conversation conversation, String userText, UsageRecord record, RetrievalResult rr,
                                   PipelineSettings settings, long started, List<ChatMessage> history) {
        record.setStatus(RequestStatus.NO_CONTEXT);
        record.setUsageSource(UsageSource.NONE);
        record.setSystemTokens(0); // nothing was sent to the LLM
        record.setQuestionTokens(0);
        record.setLatencyMs(elapsed(started));
        record.setDetail(String.format("No chunk passed the relevance filter (best similarity %.3f)", rr.bestScore()));
        usage.save(record);
        conversations.saveExchange(conversation,
                ChatMessage.user(conversation.getId(), userText, record.getRequestId()),
                ChatMessage.assistant(conversation.getId(), PromptBuilderConstants.NOT_FOUND, "NOT_FOUND", List.of(),
                        record.getRequestId(), 0, 0, 0.0),
                conversation.getSummary());
        MemoryContext none = new MemoryContext(List.of(), null, 0, 0, 0, 0,
                (int) history.stream().filter(ChatMessage::isDialogue).count());
        return new ChatResponse(conversation.getId(), record.getRequestId(), PromptBuilderConstants.NOT_FOUND, List.of(),
                "NOT_FOUND", new ChatResponse.Usage(0, 0, 0, 0.0, costs.currency(), UsageSource.NONE.name(),
                new ChatResponse.Breakdown(0, 0, 0, 0, 0), settings.maxOutputTokens()),
                List.of(), retrievalInfo(rr, 0, 0), memoryInfo(none), budgetInfo(budgets.status(record.getUserId())),
                settings.mode().name(), llm.provider(), record.getModel(), record.getLatencyMs(), Instant.now().toString());
    }

    private ChatResponse blocked(Conversation conversation, String userText, UsageRecord record, BudgetDecision decision,
                                 PipelineSettings settings, long started) {
        record.setStatus(RequestStatus.BLOCKED_BUDGET);
        record.setUsageSource(UsageSource.NONE);
        record.setInputTokens(0);
        record.setOutputTokens(0);
        record.setTotalTokens(0);
        record.setLatencyMs(elapsed(started));
        record.setDetail(decision.reason());
        usage.save(record);
        conversations.saveExchange(conversation,
                ChatMessage.user(conversation.getId(), userText, record.getRequestId()),
                ChatMessage.assistant(conversation.getId(), decision.message(), "BUDGET_EXCEEDED", List.of(),
                        record.getRequestId(), 0, 0, 0.0),
                conversation.getSummary());
        BudgetStatus s = decision.status();
        return new ChatResponse(conversation.getId(), record.getRequestId(), decision.message(), List.of(), "BUDGET_EXCEEDED",
                new ChatResponse.Usage(0, 0, 0, 0.0, costs.currency(), UsageSource.NONE.name(),
                        new ChatResponse.Breakdown(0, 0, 0, 0, record.getEstimatedInputTokens()), 0),
                List.of(), null, null, budgetInfo(s), settings.mode().name(), llm.provider(), record.getModel(),
                record.getLatencyMs(), Instant.now().toString());
    }

    /** A call that reached the provider and was billed but produced no usable answer. */
    private void recordBilledFailure(UsageRecord record, LlmResponse response, String model, long started, String message) {
        record.setStatus(RequestStatus.ERROR);
        if (response.hasUsage()) {
            record.setUsageSource(UsageSource.ACTUAL);
            record.setInputTokens(response.inputTokens());
            record.setOutputTokens(response.outputTokens());
            record.setTotalTokens(response.inputTokens() + response.outputTokens());
            record.setEstimatedCost(costs.cost(model, response.inputTokens(), response.outputTokens()));
            record.setReasoningTokens(response.reasoningTokens());
        } else {
            record.setUsageSource(UsageSource.NONE);
        }
        record.setProviderRequestId(response.providerRequestId());
        record.setLatencyMs(elapsed(started));
        record.setDetail(message);
        usage.save(record);
    }

    private void fail(UsageRecord record, long started, String message) {
        record.setStatus(RequestStatus.ERROR);
        record.setUsageSource(UsageSource.NONE);
        record.setLatencyMs(elapsed(started));
        record.setDetail(message);
        usage.save(record);
    }

    private static ChatResponse.Retrieval retrievalInfo(RetrievalResult rr, int droppedForBudget, int used) {
        return new ChatResponse.Retrieval(rr.query(), rr.candidates().size(), rr.belowThreshold(), rr.duplicatesRemoved(),
                rr.droppedOverCap(), droppedForBudget, used, round(rr.bestScore()));
    }

    private static ChatResponse.Memory memoryInfo(MemoryContext m) {
        return new ChatResponse.Memory(m.totalMessages(), m.recentMessagesUsed(), m.summarizedMessages(),
                m.droppedMessages(), m.summary() != null);
    }

    private static ChatResponse.Budget budgetInfo(BudgetStatus s) {
        return new ChatResponse.Budget(s.tokensUsedToday(), s.maxDailyTokens(), round8(s.costUsedToday()),
                s.maxDailyCost(), s.currency(), s.resetsAt());
    }

    private static long elapsed(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static double round8(double v) {
        return Math.round(v * 1e8) / 1e8;
    }
}
