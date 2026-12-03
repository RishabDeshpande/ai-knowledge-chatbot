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
import com.company.chatbot.llm.LlmDispatcher;
import com.company.chatbot.llm.LlmException;
import com.company.chatbot.llm.LlmOverloadedException;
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
import com.company.chatbot.verification.AnswerVerification;
import com.company.chatbot.verification.VerificationPolicy;
import com.company.chatbot.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
    private final VerificationPolicy verification;
    private final LlmDispatcher dispatcher;
    /**
     * Finishes requests after the provider answered (parsing, verification, persistence). Fixed size; its queue can
     * never fill because at most max-concurrent-calls + max-queued-calls requests exist at once, and CallerRuns
     * guarantees a completed provider call is always recorded rather than dropped.
     */
    private final ThreadPoolExecutor completionExecutor;

    public ChatService(AiProperties properties, ConversationService conversations, ConversationMemoryService memoryService,
                       QueryProcessor queryProcessor, RetrievalService retrieval, PromptBuilder promptBuilder,
                       LlmClient llm, TokenCounter tokens, CostCalculator costs, BudgetService budgets,
                       UsageService usage, AnswerParser parser, VerificationPolicy verification, LlmDispatcher dispatcher) {
        this.dispatcher = dispatcher;
        AiProperties.Concurrency c = properties.getConcurrency();
        int threads = Math.max(1, c.getCompletionThreads());
        AtomicInteger n = new AtomicInteger();
        this.completionExecutor = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(16, c.getMaxConcurrentCalls() + c.getMaxQueuedCalls() + 16)),
                r -> {
                    Thread t = new Thread(r, "chat-complete-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.CallerRunsPolicy());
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
        this.verification = verification;
    }

    public ChatResponse chat(String userId, ChatRequest request) {
        return chat(userId, request, true);
    }

    /**
     * Blocking form of {@link #chatAsync}, for callers that run on their own background thread (the optimization
     * experiment and the RAG evaluation). Errors are rethrown as they would be returned by the API.
     *
     * @param enforceBudget false only for the admin optimization experiment and the evaluation
     */
    public ChatResponse chat(String userId, ChatRequest request, boolean enforceBudget) {
        try {
            return chatAsync(userId, request, enforceBudget).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
    }

    /**
     * One chat turn without holding a thread while the LLM generates:
     * <ol>
     *   <li>on the calling (request) thread: budget pre-check, retrieval, token budgets, prompt, the precise budget
     *       check and a reservation of the request's worst-case tokens/cost;</li>
     *   <li>the provider call through {@link LlmDispatcher} (bounded concurrency and queue, non-blocking I/O);</li>
     *   <li>on the bounded completion pool: answer parsing, claim verification, usage/cost record and conversation
     *       persistence, then the budget reservation is released.</li>
     * </ol>
     * Requests that need no LLM call (not found, budget exceeded) complete immediately. Each request makes at most one
     * provider call and writes exactly one usage record.
     */
    public CompletableFuture<ChatResponse> chatAsync(String userId, ChatRequest request, boolean enforceBudget) {
        Prepared p;
        try {
            p = prepare(userId, request, enforceBudget);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        if (p.immediate != null) {
            return CompletableFuture.completedFuture(p.immediate);
        }
        return dispatcher.submit(p.llmRequest).handleAsync((response, error) -> {
            try {
                if (error != null) {
                    throw failed(p, error instanceof CompletionException && error.getCause() != null ? error.getCause() : error);
                }
                return finish(p, response);
            } finally {
                budgets.release(p.reservation);
            }
        }, completionExecutor);
    }

    /** Everything decided before the provider call; {@code immediate} is set when no call is needed. */
    private static final class Prepared {
        ChatResponse immediate;
        String userId;
        String requestId;
        long started;
        PipelineMode mode;
        PipelineSettings settings;
        String userText;
        Conversation conversation;
        String model;
        UsageRecord record;
        RetrievalResult rr;
        List<IndexedChunk> chunks;
        int droppedForBudget;
        MemoryContext memory;
        int systemT;
        int questionT;
        int contextT;
        int estimatedInput;
        int maxOut;
        BudgetService.Reservation reservation = BudgetService.Reservation.NONE;
        LlmRequest llmRequest;

        static Prepared done(ChatResponse response) {
            Prepared p = new Prepared();
            p.immediate = response;
            return p;
        }
    }

    private Prepared prepare(String userId, ChatRequest request, boolean enforceBudget) {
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
                return Prepared.done(blocked(conversation, userText, record, pre, settings, started));
            }
        }
        String configProblem = llm.configurationProblem();
        if (configProblem != null) {
            fail(record, started, configProblem);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LLM_NOT_CONFIGURED", configProblem);
        }

        // 2. query processing + retrieval
        List<ChatMessage> history = conversations.messages(conversation.getId());
        List<String> previousQuestions = history.stream().filter(m -> m.getRole() == MessageRole.USER)
                .map(ChatMessage::getContent).toList();
        previousQuestions = previousQuestions.subList(
                Math.max(0, previousQuestions.size() - QueryProcessor.MAX_CONTEXT_TURNS), previousQuestions.size());
        String question = queryProcessor.cleanup(userText);
        RetrievalResult rr = retrieveInConversation(userText, previousQuestions, settings);
        List<IndexedChunk> selected = rr.selected().stream().map(ScoredChunk::chunk).toList();
        record.setChunksRetrieved(rr.candidates().size());
        record.setChunksDeduplicated(rr.duplicatesRemoved());

        int systemT = promptBuilder.systemTokens();
        int questionT = promptBuilder.questionTokens(question);
        record.setSystemTokens(systemT);
        record.setQuestionTokens(questionT);

        if (selected.isEmpty()) {
            // Nothing relevant in the knowledge base: answer "not found" without spending LLM tokens.
            return Prepared.done(noContext(conversation, userText, record, rr, settings, started, history));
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
                return Prepared.done(noContext(conversation, userText, record, rr, settings, started, history));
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
        BudgetService.Reservation reservation = BudgetService.Reservation.NONE;
        if (enforceBudget) {
            // atomic per user: concurrent requests cannot all pass against the same remaining budget
            BudgetService.Checked checked = budgets.checkAndReserve(userId, estimatedInput, maxOut, model);
            BudgetDecision decision = checked.decision();
            if (!decision.allowed()) {
                return Prepared.done(blocked(conversation, userText, record, decision, settings, started));
            }
            maxOut = decision.maxOutputTokens();
            reservation = checked.reservation();
        }
        record.setMaxOutputTokens(maxOut);

        Prepared p = new Prepared();
        p.userId = userId;
        p.requestId = requestId;
        p.started = started;
        p.mode = mode;
        p.settings = settings;
        p.userText = userText;
        p.conversation = conversation;
        p.model = model;
        p.record = record;
        p.rr = rr;
        p.chunks = chunks;
        p.droppedForBudget = droppedForBudget;
        p.memory = memory;
        p.systemT = systemT;
        p.questionT = questionT;
        p.contextT = contextT;
        p.estimatedInput = estimatedInput;
        p.maxOut = maxOut;
        p.reservation = reservation;
        // 5. the LLM call itself is made by chatAsync (non-blocking, bounded)
        p.llmRequest = new LlmRequest(model, messages, maxOut, properties.getTemperature(), question, chunks);
        return p;
    }

    /** Records a failed provider call (once) and converts it to the API error the client receives. */
    private RuntimeException failed(Prepared p, Throwable error) {
        if (error instanceof LlmOverloadedException o) {
            fail(p.record, p.started, "Not sent to the LLM: " + o.getMessage());
            return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LLM_OVERLOADED", o.getMessage(), o.getRetryAfterSeconds());
        }
        if (error instanceof LlmException e) {
            fail(p.record, p.started, e.getMessage());
            if (e.getProviderStatus() == 429) {
                return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LLM_RATE_LIMITED", e.getMessage(),
                        e.getRetryAfterSeconds() == null ? null : (long) e.getRetryAfterSeconds());
            }
            return new ApiException(e.isConfigurationError() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY,
                    "LLM_ERROR", e.getMessage());
        }
        fail(p.record, p.started, "LLM call failed: " + error.getClass().getSimpleName());
        log.warn("LLM call failed unexpectedly: {}", error.getClass().getName());
        return new ApiException(HttpStatus.BAD_GATEWAY, "LLM_ERROR", "The LLM call failed. Please try again.");
    }

    /** After the provider answered: parse, verify, record usage and cost, persist the exchange. */
    private ChatResponse finish(Prepared p, LlmResponse response) {
        String userId = p.userId;
        String requestId = p.requestId;
        long started = p.started;
        PipelineMode mode = p.mode;
        PipelineSettings settings = p.settings;
        String userText = p.userText;
        Conversation conversation = p.conversation;
        String model = p.model;
        UsageRecord record = p.record;
        RetrievalResult rr = p.rr;
        List<IndexedChunk> chunks = p.chunks;
        int droppedForBudget = p.droppedForBudget;
        MemoryContext memory = p.memory;
        int systemT = p.systemT;
        int questionT = p.questionT;
        int contextT = p.contextT;
        int estimatedInput = p.estimatedInput;
        int maxOut = p.maxOut;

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
        // Claim-level check against the chunks that were actually in the prompt. Never fails the request.
        VerificationPolicy.Decision checked = verify(parsed, status, chunks);
        AnswerVerification ver = checked.verification();
        String answer = checked.answer();
        boolean withheld = !status.equals(checked.status());
        status = checked.status();
        List<String> shownSources = withheld ? List.of() : parsed.sources();
        if (ver != null) {
            record.setVerificationStatus(ver.status());
            record.setClaimsTotal(ver.total());
            record.setClaimsSupported(ver.count(AnswerVerification.Outcome.SUPPORTED));
            record.setClaimsFlagged(ver.flagged());
        }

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
                + (response.finishReason() != null ? "; finish=" + response.finishReason() : "")
                + (ver != null ? "; verification=" + ver.status() + (ver.action().equals("NONE") ? "" : "/" + ver.action()) : ""));
        usage.save(record);

        conversations.saveExchange(conversation,
                ChatMessage.user(conversation.getId(), userText, requestId),
                ChatMessage.assistant(conversation.getId(), answer, status, shownSources, requestId, inTok, outTok, cost,
                        VerificationPolicy.toJson(ver)),
                memory.summary());

        if (settings.enforceTokenBudgets() && estimatedInput > settings.maxInputTokens()) {
            log.warn("Estimated input {} exceeded max-input-tokens {}", estimatedInput, settings.maxInputTokens());
        }
        final List<IndexedChunk> usedChunks = chunks;
        List<ChatResponse.Citation> citations = rr.selected().stream()
                .filter(sc -> usedChunks.contains(sc.chunk()) && shownSources.contains(sc.chunk().sourceFile()))
                .map(sc -> new ChatResponse.Citation(sc.chunk().sourceFile(), sc.chunk().section(), round(sc.score()),
                        sc.chunk().promptText()))
                .toList();
        return new ChatResponse(conversation.getId(), requestId, answer, shownSources, status,
                new ChatResponse.Usage(inTok, outTok, inTok + outTok, cost, costs.currency(), source.name(),
                        new ChatResponse.Breakdown(systemT, questionT, memory.tokens(), contextT, estimatedInput), maxOut,
                        response.reasoningTokens()),
                citations, retrievalInfo(rr, droppedForBudget, chunks.size()), memoryInfo(memory),
                budgetInfo(budgets.status(userId)), mode.name(), llm.provider(), model, record.getLatencyMs(),
                Instant.now().toString(), ver);
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        completionExecutor.shutdown();
    }

    private VerificationPolicy.Decision verify(AnswerParser.ParsedAnswer parsed, String status, List<IndexedChunk> chunks) {
        try {
            return verification.apply(parsed.answer(), status, chunks, parsed.sources(), parsed.sourcesInferred());
        } catch (RuntimeException | StackOverflowError | LinkageError e) {   // last guard; the policy contains verifier failures
            log.warn("Verification policy failed: {}", e.getClass().getSimpleName());
            return new VerificationPolicy.Decision(parsed.answer(), status, null);
        }
    }

    /**
     * Query cleanup, follow-up expansion, compound-question decomposition and vector retrieval for one user turn,
     * exactly as {@link #chat} performs it.
     * Public so the RAG evaluation measures the same retrieval the chat uses, without duplicating it.
     *
     * @param previousUserQuestion the previous user message of the conversation, or null
     */
    public RetrievalResult retrieve(String userText, String previousUserQuestion, PipelineSettings settings) {
        return retrieveInConversation(userText,
                previousUserQuestion == null ? List.of() : List.of(previousUserQuestion), settings);
    }

    /**
     * Context-aware retrieval for one user turn (what {@link #chat} uses).
     * <ul>
     *   <li>Not a follow-up: the question alone (with compound-question decomposition).</li>
     *   <li>A follow-up that depends on the earlier turn ("Can I carry them forward?", "What about meals?"): the
     *       question is embedded together with the conversation context
     *       ({@link QueryProcessor#conversationContext}: the previous question, and the one before when needed);
     *       the evidence is kept only if it covers most of the follow-up's own words
     *       ({@link RetrievalService#requireOwnWordsCovered}), so "Are they taxable?" cannot pass on leave evidence.</li>
     *   <li>A follow-up that names its own subject ("What about sick leave?", "What about the CEO's salary?"): the
     *       question alone is retrieved first; chunks found only through the context are kept when the question itself
     *       is related to them ({@code ai.retrieval.follow-up-min-own-similarity}). A change of subject therefore
     *       gets its own evidence first, and an unsupported follow-up cannot pass the relevance gate on the previous
     *       topic's evidence.</li>
     * </ul>
     *
     * @param previousUserQuestions the conversation's earlier user messages, oldest first (may be empty)
     */
    public RetrievalResult retrieveInConversation(String userText, List<String> previousUserQuestions, PipelineSettings settings) {
        String question = queryProcessor.cleanup(userText);
        String context = queryProcessor.conversationContext(question, previousUserQuestions);
        if (context == null) {
            return retrieveWithContext(question, null, settings);
        }
        if (!queryProcessor.isSelfContained(question)) {
            // depends on the earlier turn: the context finds the topic, but the follow-up's own words must be covered
            return retrieval.requireOwnWordsCovered(retrieveWithContext(question, context, settings), question);
        }
        RetrievalResult own = retrieveWithContext(question, null, settings);
        RetrievalResult contextual = retrieval.requireOwnRelevance(
                retrieval.retrieve(context + " " + question, settings), question,
                properties.getRetrieval().getFollowUpMinOwnSimilarity());
        return retrieval.merge(List.of(own, contextual), settings);
    }

    private RetrievalResult retrieveWithContext(String question, String context, PipelineSettings settings) {
        List<String> parts = properties.getRetrieval().isDecomposeCompoundQuestions()
                ? queryProcessor.subQuestions(question) : List.of(question);
        if (parts.size() < 2) {
            return retrieval.retrieve(queryProcessor.retrievalQuery(question, context), settings);
        }
        // Each sub-question is retrieved on its own; a pronoun in a later part refers to the first part.
        List<RetrievalResult> results = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            String partContext = i == 0 ? context : parts.get(0);
            results.add(retrieval.retrieve(queryProcessor.retrievalQuery(parts.get(i), partContext), settings));
        }
        return retrieval.merge(results, settings);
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
