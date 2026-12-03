package com.company.chatbot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** GET /api/usage aggregates persisted records and explains where tokens go. */
class UsageApiTest extends AbstractIntegrationTest {

    private JsonNode fetch(String url, String user) throws Exception {
        return json.readTree(mvc.perform(get(url).with(as(user))).andReturn().getResponse().getContentAsString());
    }

    @Test
    void usageReflectsRequestsForTheUser() throws Exception {
        String user = newUser();
        JsonNode a = chat(user, null, "How many annual leave days are provided each year?");
        JsonNode b = chat(user, a.path("conversationId").asText(), "What is the CEO's salary?");

        JsonNode u = fetch("/api/usage?scope=me", user);
        assertThat(u.path("requests").asLong()).isEqualTo(2);
        assertThat(u.path("inputTokens").asLong()).isEqualTo(a.path("usage").path("inputTokens").asLong());
        assertThat(u.path("outputTokens").asLong()).isEqualTo(a.path("usage").path("outputTokens").asLong());
        assertThat(u.path("totalTokens").asLong()).isEqualTo(u.path("inputTokens").asLong() + u.path("outputTokens").asLong());
        assertThat(u.path("requestsByStatus").path("SUCCESS").asLong()).isEqualTo(1);
        assertThat(u.path("requestsByStatus").path("NO_CONTEXT").asLong()).isEqualTo(1);
        JsonNode br = u.path("breakdown");
        assertThat(br.path("contextTokens").asLong()).isPositive();
        assertThat(br.path("systemPromptTokens").asLong()).isPositive();
        assertThat(u.path("estimatedCost").isNumber()).isTrue();
        assertThat(u.path("daily").size()).isEqualTo(1);
        assertThat(u.path("byMode").get(0).path("key").asText()).isEqualTo("OPTIMIZED");

        JsonNode records = fetch("/api/usage/records?scope=me", user);
        assertThat(records.size()).isEqualTo(2);
        assertThat(records.get(0).path("status").asText()).isEqualTo("NO_CONTEXT");
        assertThat(records.get(1).path("usageSource").asText()).isEqualTo("ESTIMATED");

        JsonNode budget = fetch("/api/usage/budget", user);
        assertThat(budget.path("tokensUsedToday").asLong()).isEqualTo(u.path("totalTokens").asLong());
        assertThat(budget.path("maxDailyTokens").asLong()).isEqualTo(10000);

        // the default scope is the caller's own usage; all-users analytics need ADMIN_TOKEN (not set in this profile)
        JsonNode dflt = fetch("/api/usage", user);
        assertThat(dflt.path("scope").asText()).isEqualTo("user:" + user);
        assertThat(dflt.path("requests").asLong()).isEqualTo(2);
        JsonNode all = fetch("/api/usage?scope=all", user);
        assertThat(all.path("error").asText()).isEqualTo("ANALYTICS_REQUIRE_ADMIN_TOKEN");
        assertThat(b.path("status").asText()).isEqualTo("NOT_FOUND");
    }
}
