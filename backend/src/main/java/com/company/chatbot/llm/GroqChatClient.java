package com.company.chatbot.llm;

import com.company.chatbot.config.AiProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Client for Groq's OpenAI-compatible Chat Completions API ({@code POST {base-url}/chat/completions},
 * base URL {@code https://api.groq.com/openai/v1}).
 * <ul>
 *   <li>Auth: {@code Authorization: Bearer <GROQ_API_KEY>}; the key is never logged or returned.</li>
 *   <li>Output limit sent as {@code max_completion_tokens}; for gpt-oss reasoning models also
 *       {@code reasoning_effort} and {@code include_reasoning=false} (reasoning tokens are billed as output).</li>
 *   <li>Only parameters Groq supports are sent (no n, logprobs, logit_bias, messages[].name).</li>
 *   <li>Actual usage ({@code prompt_tokens}, {@code completion_tokens}, {@code total_tokens},
 *       {@code completion_tokens_details.reasoning_tokens}) is parsed from every response.</li>
 * </ul>
 */
public class GroqChatClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(GroqChatClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AiProperties.Groq config;
    private final RestClient restClient;

    public GroqChatClient(AiProperties properties) {
        this.config = properties.getGroq();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(Duration.ofSeconds(config.getTimeoutSeconds()));
        this.restClient = RestClient.builder()
                .baseUrl(trimTrailingSlash(config.getBaseUrl()))
                .requestFactory(factory)
                .build();
    }

    @Override
    public String provider() {
        return "groq";
    }

    @Override
    public String configurationProblem() {
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            return "GROQ_API_KEY is not set. Put it in the project's .env file (see .env.example) or the environment, "
                    + "or start with AI_PROVIDER=local to use the offline extractive answerer.";
        }
        return null;
    }

    /** Max seconds to wait for one automatic retry when Groq answers 429 with a short Retry-After. */
    static final int MAX_AUTO_RETRY_WAIT_SECONDS = 5;

    @Override
    public LlmResponse complete(LlmRequest request) {
        try {
            return completeOnce(request);
        } catch (LlmException e) {
            Integer wait = e.getRetryAfterSeconds();
            if (e.getProviderStatus() == 429 && wait != null && wait <= MAX_AUTO_RETRY_WAIT_SECONDS) {
                log.info("Groq rate limit hit; retrying once after {} s", wait);
                sleep(wait);
                return completeOnce(request);
            }
            throw e;
        }
    }

    private static void sleep(int seconds) {
        try {
            Thread.sleep(Math.max(1, seconds) * 1000L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private LlmResponse completeOnce(LlmRequest request) {
        String problem = configurationProblem();
        if (problem != null) {
            throw new LlmException(problem, true);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.model());
        body.put("messages", request.messages().stream()
                .map(m -> Map.of("role", m.role(), "content", m.content())).toList());
        body.put(config.getTokenLimitParam(), request.maxOutputTokens());
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        if (config.getReasoningEffort() != null && !config.getReasoningEffort().isBlank()) {
            body.put("reasoning_effort", config.getReasoningEffort());
        }
        if (config.getIncludeReasoning() != null) {
            body.put("include_reasoning", config.getIncludeReasoning());
        }
        try {
            JsonNode json = restClient.post()
                    .uri("/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + config.getApiKey())
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
            return parse(json);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            String providerMessage = providerMessage(e.getResponseBodyAsString());
            Integer retryAfter = parseRetryAfter(e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst("retry-after"));
            log.warn("Groq returned HTTP {} ({})", status, providerMessage);
            String hint = switch (status) {
                case 401 -> "authentication failed - check GROQ_API_KEY";
                case 403 -> "access denied for this key or model";
                case 404 -> "model or endpoint not found - check GROQ_MODEL / GROQ_BASE_URL";
                case 413 -> "request too large for the model";
                case 429 -> "Groq rate limit or quota exceeded"
                        + (e.getResponseHeaders() != null && e.getResponseHeaders().getFirst("retry-after") != null
                        ? " - retry after " + e.getResponseHeaders().getFirst("retry-after") + " s" : "");
                case 400 -> "request rejected";
                default -> status >= 500 ? "Groq is temporarily unavailable" : "request rejected";
            };
            throw new LlmException("LLM provider error (HTTP " + status + "): " + hint
                    + (providerMessage.isEmpty() ? "" : " - " + providerMessage), e, status, retryAfter);
        } catch (ResourceAccessException e) {
            boolean timeout = e.getMostSpecificCause() instanceof HttpTimeoutException;
            throw new LlmException(timeout
                    ? "The LLM provider did not respond within " + config.getTimeoutSeconds() + " s"
                    : "Could not reach the LLM provider: " + e.getMostSpecificCause().getClass().getSimpleName(), e);
        }
    }

    static LlmResponse parse(JsonNode json) {
        if (json == null || !json.path("choices").isArray() || json.path("choices").isEmpty()) {
            throw new LlmException("LLM provider returned no choices", false);
        }
        JsonNode choice = json.path("choices").get(0);
        JsonNode contentNode = choice.path("message").path("content");
        String content = contentNode.isNull() || contentNode.isMissingNode() ? "" : contentNode.asText("");
        JsonNode usage = json.path("usage");
        Integer in = usage.hasNonNull("prompt_tokens") ? usage.get("prompt_tokens").asInt() : null;
        Integer out = usage.hasNonNull("completion_tokens") ? usage.get("completion_tokens").asInt() : null;
        Integer total = usage.hasNonNull("total_tokens") ? usage.get("total_tokens").asInt()
                : (in != null && out != null ? in + out : null);
        JsonNode details = usage.path("completion_tokens_details");
        Integer reasoning = details.hasNonNull("reasoning_tokens") ? details.get("reasoning_tokens").asInt() : null;
        return new LlmResponse(content, in, out, total, json.path("model").asText(null),
                json.path("id").asText(null), choice.path("finish_reason").asText(null), reasoning);
    }

    static Integer parseRetryAfter(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            return (int) Math.ceil(Double.parseDouble(header.strip()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Extracts Groq's {"error":{"message":...}} text. It never contains the API key; account identifiers
     * (organization ids) are removed before the text can reach a client.
     */
    static String providerMessage(String body) {
        try {
            String msg = MAPPER.readTree(body).path("error").path("message").asText("")
                    .replaceAll("in organization `[^`]*`\\s*", "")
                    .replaceAll("org_[A-Za-z0-9]+", "[org]");
            return msg.length() > 200 ? msg.substring(0, 200) : msg;
        } catch (Exception e) {
            return "";
        }
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
