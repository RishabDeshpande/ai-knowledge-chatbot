package com.company.chatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * All AI / RAG / token / pricing / budget settings, bound from the {@code ai.*} namespace.
 * Nothing provider-specific (keys, prices) is hard-coded: everything comes from configuration or environment variables.
 */
@ConfigurationProperties(prefix = "ai")
public class AiProperties {

    /** LLM provider: "groq" (Groq's OpenAI-compatible Chat Completions API) or "local" (offline extractive answerer). */
    private String provider = "groq";
    private String model = "openai/gpt-oss-120b";
    private PipelineMode mode = PipelineMode.OPTIMIZED;

    private int maxInputTokens = 4000;
    private int maxOutputTokens = 500;
    private int maxContextChunks = 5;
    private int maxHistoryTokens = 1200;
    /** Sampling temperature. Leave empty for models that do not accept it. */
    private Double temperature = 0.1;
    /**
     * Tokens added to every local prompt estimate before enforcing max-input-tokens and budgets, to cover provider-side
     * framing the local tokenizer cannot see (measured ~63 tokens for gpt-oss on Groq).
     */
    private int promptOverheadTokens = 80;
    /** jtokkit encoding used to estimate/budget tokens before calling the provider. */
    private String tokenizerEncoding = "o200k_base";

    private Retrieval retrieval = new Retrieval();
    private Chunking chunking = new Chunking();
    private Memory memory = new Memory();
    private Groq groq = new Groq();
    private Pricing pricing = new Pricing();
    private Budget budget = new Budget();
    private Baseline baseline = new Baseline();
    private Concurrency concurrency = new Concurrency();

    /**
     * Bounds on LLM work ({@code ai.concurrency.*}). Provider calls are non-blocking: no request thread waits for
     * the provider. At most {@code maxConcurrentCalls} calls are in flight, at most {@code maxQueuedCalls} wait for a
     * slot (each for at most {@code queueTimeoutSeconds}); beyond that a request gets 503 LLM_OVERLOADED at once.
     */
    public static class Concurrency {
        private int maxConcurrentCalls = 8;
        private int maxQueuedCalls = 32;
        private int queueTimeoutSeconds = 20;
        /** Threads that finish a request after the provider answered (parse, verify, persist). */
        private int completionThreads = 4;

        public int getMaxConcurrentCalls() { return maxConcurrentCalls; }
        public void setMaxConcurrentCalls(int v) { this.maxConcurrentCalls = v; }
        public int getMaxQueuedCalls() { return maxQueuedCalls; }
        public void setMaxQueuedCalls(int v) { this.maxQueuedCalls = v; }
        public int getQueueTimeoutSeconds() { return queueTimeoutSeconds; }
        public void setQueueTimeoutSeconds(int v) { this.queueTimeoutSeconds = v; }
        public int getCompletionThreads() { return completionThreads; }
        public void setCompletionThreads(int v) { this.completionThreads = v; }
    }

    public Concurrency getConcurrency() { return concurrency; }
    public void setConcurrency(Concurrency concurrency) { this.concurrency = concurrency; }

    public static class Retrieval {
        /** Number of candidate chunks fetched from the vector store before filtering. */
        private int topK = 8;
        /** Minimum cosine similarity for a chunk to be considered relevant. */
        private double minSimilarity = 0.40;
        /** Chunks scoring less than (best score - relativeCutoff) are dropped as weakly related. */
        private double relativeCutoff = 0.20;
        /** Two chunks whose embeddings have cosine similarity above this are treated as duplicates. */
        private double dedupSimilarity = 0.92;
        /** Two chunks whose token-set Jaccard overlap is above this are treated as duplicates. */
        private double dedupJaccard = 0.80;
        /**
         * Retrieve each sub-question of a compound question separately and merge the results (same chunk cap).
         * Measured on the evaluation set: fixes compound questions whose second topic otherwise falls below the
         * threshold, with slightly fewer context tokens and no change to the relevance gate.
         */
        private boolean decomposeCompoundQuestions = true;
        /**
         * A follow-up that names its own subject must itself reach this similarity with a chunk that only the
         * conversation context retrieved; otherwise that chunk is dropped (context may disambiguate, not supply evidence).
         */
        private double followUpMinOwnSimilarity = 0.30;

        public int getTopK() { return topK; }
        public void setTopK(int topK) { this.topK = topK; }
        public double getMinSimilarity() { return minSimilarity; }
        public void setMinSimilarity(double minSimilarity) { this.minSimilarity = minSimilarity; }
        public double getRelativeCutoff() { return relativeCutoff; }
        public void setRelativeCutoff(double relativeCutoff) { this.relativeCutoff = relativeCutoff; }
        public double getDedupSimilarity() { return dedupSimilarity; }
        public void setDedupSimilarity(double dedupSimilarity) { this.dedupSimilarity = dedupSimilarity; }
        public double getDedupJaccard() { return dedupJaccard; }
        public void setDedupJaccard(double dedupJaccard) { this.dedupJaccard = dedupJaccard; }
        public boolean isDecomposeCompoundQuestions() { return decomposeCompoundQuestions; }
        public void setDecomposeCompoundQuestions(boolean v) { this.decomposeCompoundQuestions = v; }
        public double getFollowUpMinOwnSimilarity() { return followUpMinOwnSimilarity; }
        public void setFollowUpMinOwnSimilarity(double v) { this.followUpMinOwnSimilarity = v; }
    }

    public static class Chunking {
        private int maxChunkTokens = 120;
        private int overlapSentences = 1;

        public int getMaxChunkTokens() { return maxChunkTokens; }
        public void setMaxChunkTokens(int maxChunkTokens) { this.maxChunkTokens = maxChunkTokens; }
        public int getOverlapSentences() { return overlapSentences; }
        public void setOverlapSentences(int overlapSentences) { this.overlapSentences = overlapSentences; }
    }

    public static class Memory {
        /** Number of most recent user/assistant exchanges sent verbatim. */
        private int recentExchanges = 5;
        /** Maximum tokens of the rolling summary of older messages. */
        private int summaryMaxTokens = 300;

        public int getRecentExchanges() { return recentExchanges; }
        public void setRecentExchanges(int recentExchanges) { this.recentExchanges = recentExchanges; }
        public int getSummaryMaxTokens() { return summaryMaxTokens; }
        public void setSummaryMaxTokens(int summaryMaxTokens) { this.summaryMaxTokens = summaryMaxTokens; }
    }

    /** Groq Chat Completions API settings (https://api.groq.com/openai/v1). */
    public static class Groq {
        private String apiKey = "";
        private String baseUrl = "https://api.groq.com/openai/v1";
        /** Response timeout of one Groq call (connect + wait + read), after which the call is cancelled. */
        private int timeoutSeconds = 60;
        /** TCP/TLS connection timeout. */
        private int connectTimeoutSeconds = 10;
        /** Threads of the non-blocking HTTP client that complete responses (bounded; no thread per call). */
        private int httpThreads = 2;
        /** Request field carrying the output limit. Groq documents max_completion_tokens. */
        private String tokenLimitParam = "max_completion_tokens";
        /** Reasoning effort for reasoning models (gpt-oss: low | medium | high). Empty = do not send. */
        private String reasoningEffort = "low";
        /** Whether reasoning text is returned (gpt-oss models). Null = do not send. */
        private Boolean includeReasoning = Boolean.FALSE;

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public int getConnectTimeoutSeconds() { return connectTimeoutSeconds; }
        public void setConnectTimeoutSeconds(int v) { this.connectTimeoutSeconds = v; }
        public int getHttpThreads() { return httpThreads; }
        public void setHttpThreads(int v) { this.httpThreads = v; }
        public String getTokenLimitParam() { return tokenLimitParam; }
        public void setTokenLimitParam(String tokenLimitParam) { this.tokenLimitParam = tokenLimitParam; }
        public String getReasoningEffort() { return reasoningEffort; }
        public void setReasoningEffort(String reasoningEffort) { this.reasoningEffort = reasoningEffort; }
        public Boolean getIncludeReasoning() { return includeReasoning; }
        public void setIncludeReasoning(Boolean includeReasoning) { this.includeReasoning = includeReasoning; }
    }

    public static class Price {
        private double inputCostPer1kTokens = 0.0;
        private double outputCostPer1kTokens = 0.0;

        public Price() { }
        public Price(double in, double out) { this.inputCostPer1kTokens = in; this.outputCostPer1kTokens = out; }

        public double getInputCostPer1kTokens() { return inputCostPer1kTokens; }
        public void setInputCostPer1kTokens(double v) { this.inputCostPer1kTokens = v; }
        public double getOutputCostPer1kTokens() { return outputCostPer1kTokens; }
        public void setOutputCostPer1kTokens(double v) { this.outputCostPer1kTokens = v; }
    }

    public static class Pricing extends Price {
        private String currency = "USD";
        /** Optional per-model overrides, keyed by model name. */
        private Map<String, Price> models = new HashMap<>();

        public String getCurrency() { return currency; }
        public void setCurrency(String currency) { this.currency = currency; }
        public Map<String, Price> getModels() { return models; }
        public void setModels(Map<String, Price> models) { this.models = models; }
    }

    public static class Budget {
        private long maxDailyTokensPerUser = 10000;
        private double maxDailyCostPerUser = 0.10;
        /** Smallest output allowance worth calling the LLM for; below this the request is blocked. */
        private int minOutputTokens = 50;
        /** Time zone that defines a "day" for budgets and daily analytics. Empty = server default. */
        private String timezone = "";

        public long getMaxDailyTokensPerUser() { return maxDailyTokensPerUser; }
        public void setMaxDailyTokensPerUser(long v) { this.maxDailyTokensPerUser = v; }
        public double getMaxDailyCostPerUser() { return maxDailyCostPerUser; }
        public void setMaxDailyCostPerUser(double v) { this.maxDailyCostPerUser = v; }
        public int getMinOutputTokens() { return minOutputTokens; }
        public void setMinOutputTokens(int minOutputTokens) { this.minOutputTokens = minOutputTokens; }
        public String getTimezone() { return timezone; }
        public void setTimezone(String timezone) { this.timezone = timezone; }
    }

    /** Settings used only by BASELINE mode (the "unoptimized" comparison run). */
    public static class Baseline {
        private int topK = 15;
        private int maxOutputTokens = 1000;

        public int getTopK() { return topK; }
        public void setTopK(int topK) { this.topK = topK; }
        public int getMaxOutputTokens() { return maxOutputTokens; }
        public void setMaxOutputTokens(int maxOutputTokens) { this.maxOutputTokens = maxOutputTokens; }
    }

    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public PipelineMode getMode() { return mode; }
    public void setMode(PipelineMode mode) { this.mode = mode; }
    public int getMaxInputTokens() { return maxInputTokens; }
    public void setMaxInputTokens(int maxInputTokens) { this.maxInputTokens = maxInputTokens; }
    public int getMaxOutputTokens() { return maxOutputTokens; }
    public void setMaxOutputTokens(int maxOutputTokens) { this.maxOutputTokens = maxOutputTokens; }
    public int getMaxContextChunks() { return maxContextChunks; }
    public void setMaxContextChunks(int maxContextChunks) { this.maxContextChunks = maxContextChunks; }
    public int getMaxHistoryTokens() { return maxHistoryTokens; }
    public void setMaxHistoryTokens(int maxHistoryTokens) { this.maxHistoryTokens = maxHistoryTokens; }
    public int getPromptOverheadTokens() { return promptOverheadTokens; }
    public void setPromptOverheadTokens(int promptOverheadTokens) { this.promptOverheadTokens = promptOverheadTokens; }
    public Double getTemperature() { return temperature; }
    public void setTemperature(Double temperature) { this.temperature = temperature; }
    public String getTokenizerEncoding() { return tokenizerEncoding; }
    public void setTokenizerEncoding(String tokenizerEncoding) { this.tokenizerEncoding = tokenizerEncoding; }
    public Retrieval getRetrieval() { return retrieval; }
    public void setRetrieval(Retrieval retrieval) { this.retrieval = retrieval; }
    public Chunking getChunking() { return chunking; }
    public void setChunking(Chunking chunking) { this.chunking = chunking; }
    public Memory getMemory() { return memory; }
    public void setMemory(Memory memory) { this.memory = memory; }
    public Groq getGroq() { return groq; }
    public void setGroq(Groq groq) { this.groq = groq; }
    public Pricing getPricing() { return pricing; }
    public void setPricing(Pricing pricing) { this.pricing = pricing; }
    public Budget getBudget() { return budget; }
    public void setBudget(Budget budget) { this.budget = budget; }
    public Baseline getBaseline() { return baseline; }
    public void setBaseline(Baseline baseline) { this.baseline = baseline; }
}
