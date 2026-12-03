package com.company.chatbot.web;

import com.company.chatbot.auth.AuthProperties;
import com.company.chatbot.config.AiProperties;
import com.company.chatbot.config.RateLimitProperties;
import com.company.chatbot.llm.LlmClient;
import com.company.chatbot.token.CostCalculator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** Non-secret runtime configuration shown in the UI. Never exposes API keys. */
@RestController
@RequestMapping("/api")
public class ConfigController {

    private final AiProperties ai;
    private final RateLimitProperties rateLimit;
    private final LlmClient llm;
    private final CostCalculator costs;
    private final AdminGuard adminGuard;
    private final AuthProperties auth;

    public ConfigController(AiProperties ai, RateLimitProperties rateLimit, LlmClient llm, CostCalculator costs, AdminGuard adminGuard,
                            AuthProperties auth) {
        this.auth = auth;
        this.ai = ai;
        this.rateLimit = rateLimit;
        this.llm = llm;
        this.costs = costs;
        this.adminGuard = adminGuard;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        String model = llm.effectiveModel(ai.getModel());
        AiProperties.Price price = costs.priceFor(model);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", llm.provider());
        m.put("model", model);
        m.put("llmReady", llm.configurationProblem() == null);
        m.put("llmProblem", llm.configurationProblem());
        m.put("defaultMode", ai.getMode());
        m.put("maxInputTokens", ai.getMaxInputTokens());
        m.put("maxOutputTokens", ai.getMaxOutputTokens());
        m.put("maxContextChunks", ai.getMaxContextChunks());
        m.put("maxHistoryTokens", ai.getMaxHistoryTokens());
        m.put("topK", ai.getRetrieval().getTopK());
        m.put("minSimilarity", ai.getRetrieval().getMinSimilarity());
        m.put("recentExchanges", ai.getMemory().getRecentExchanges());
        m.put("pricing", Map.of("inputCostPer1kTokens", price.getInputCostPer1kTokens(),
                "outputCostPer1kTokens", price.getOutputCostPer1kTokens(), "currency", costs.currency()));
        m.put("budget", Map.of("maxDailyTokensPerUser", ai.getBudget().getMaxDailyTokensPerUser(),
                "maxDailyCostPerUser", ai.getBudget().getMaxDailyCostPerUser()));
        m.put("rateLimit", Map.of("enabled", rateLimit.isEnabled(), "requestsPerMinute", rateLimit.getRequestsPerMinute(),
                "ipRequestsPerMinute", rateLimit.getIpRequestsPerMinute(),
                "globalRequestsPerMinute", rateLimit.getGlobalRequestsPerMinute()));
        m.put("auth", Map.of("signupEnabled", auth.isSignupEnabled(), "minPasswordLength", auth.getMinPasswordLength()));
        m.put("adminTokenRequired", adminGuard.enabled());
        return m;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "llmReady", llm.configurationProblem() == null);
    }
}
