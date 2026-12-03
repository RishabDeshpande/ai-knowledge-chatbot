package com.company.chatbot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Security regression for audit finding S1: the usage endpoints must not reveal other users' ids, conversation ids,
 * conversation titles or claim-verification evidence. All-users analytics need the admin token.
 */
@TestPropertySource(properties = "app.admin-token=usage-test-admin-token-0123456789")
class UsagePrivacyTest extends AbstractIntegrationTest {

    private static final String TOKEN = "usage-test-admin-token-0123456789";
    private static final String QUESTION = "How many annual leave days are provided each year?";

    private MockHttpServletResponse send(MockHttpServletRequestBuilder req, String user, String token) throws Exception {
        req = req.with(as(user));
        if (token != null) {
            req = req.header("X-Admin-Token", token);
        }
        return mvc.perform(req).andReturn().getResponse();
    }

    private String body(MockHttpServletRequestBuilder req, String user, String token) throws Exception {
        MockHttpServletResponse r = send(req, user, token);
        assertThat(r.getStatus()).isEqualTo(200);
        return r.getContentAsString();
    }

    /** A user with one verified answer; returns that chat response. */
    private JsonNode ownerWithAnswer(String owner) throws Exception {
        JsonNode r = chat(owner, null, QUESTION);
        assertThat(r.path("status").asText()).isEqualTo("ANSWERED");
        assertThat(r.path("verification").path("claims").size()).isPositive();
        return r;
    }

    @Test
    void oneUserCannotSeeAnotherUsersRecordsIdsTitlesOrEvidence() throws Exception {
        String owner = newUser();
        JsonNode r = ownerWithAnswer(owner);
        String conversationId = r.path("conversationId").asText();
        String evidence = r.path("verification").path("claims").get(0).path("evidence").get(0).path("excerpt").asText();
        String other = newUser();

        for (String url : new String[]{"/api/usage", "/api/usage?scope=me", "/api/usage/records", "/api/usage/records?scope=me",
                "/api/usage?scope=other", "/api/usage/records?limit=500"}) {
            String seen = body(get(url), other, null);
            assertThat(seen).as(url).doesNotContain(owner).doesNotContain(conversationId)
                    .doesNotContain(QUESTION).doesNotContain(evidence);
        }
        // the other user's own conversation list does not include the owner's conversation
        assertThat(body(get("/api/conversations"), other, null)).doesNotContain(conversationId).doesNotContain(QUESTION);
    }

    @Test
    void allUsersAnalyticsRequireAValidAdminToken() throws Exception {
        String owner = newUser();
        ownerWithAnswer(owner);
        String other = newUser();
        for (String url : new String[]{"/api/usage?scope=all", "/api/usage/records?scope=all", "/api/usage/records?scope=ALL&limit=500"}) {
            for (String token : new String[]{null, "", "wrong", TOKEN.substring(1)}) {
                MockHttpServletResponse res = send(get(url), other, token);
                assertThat(res.getStatus()).as(url + " token=" + token).isEqualTo(403);
                assertThat(res.getContentAsString()).doesNotContain(owner);
            }
        }
    }

    @Test
    void adminAnalyticsStillWork() throws Exception {
        String owner = newUser();
        JsonNode r = ownerWithAnswer(owner);
        String conversationId = r.path("conversationId").asText();

        JsonNode summary = json.readTree(body(get("/api/usage?scope=all"), "some-admin", TOKEN));
        assertThat(summary.path("scope").asText()).isEqualTo("all");
        assertThat(summary.path("requests").asLong()).isPositive();
        assertThat(summary.path("topConversations").size()).isPositive();   // top 10 by tokens across all users

        JsonNode records = json.readTree(body(get("/api/usage/records?scope=all&limit=500"), "some-admin", TOKEN));
        assertThat(records.toString()).contains(owner).contains(conversationId);
        // even for the admin, the listing carries only the verification summary, never claim or evidence text
        assertThat(records.toString()).contains("verificationStatus").doesNotContain("\"claims\"").doesNotContain("excerpt");
    }

    @Test
    void perUserUsageStatisticsStillWork() throws Exception {
        String owner = newUser();
        JsonNode r = ownerWithAnswer(owner);
        chat(owner, r.path("conversationId").asText(), "What is the CEO's salary?");

        JsonNode mine = json.readTree(body(get("/api/usage"), owner, null));
        assertThat(mine.path("scope").asText()).isEqualTo("user:" + owner);
        assertThat(mine.path("requests").asLong()).isEqualTo(2);
        assertThat(mine.path("totalTokens").asLong()).isEqualTo(r.path("usage").path("totalTokens").asLong());
        assertThat(mine.path("topConversations").toString()).contains(r.path("conversationId").asText());

        JsonNode records = json.readTree(body(get("/api/usage/records"), owner, null));
        assertThat(records.size()).isEqualTo(2);
        records.forEach(x -> assertThat(x.path("userId").asText()).isEqualTo(owner));
        assertThat(json.readTree(body(get("/api/usage/budget"), owner, null)).path("tokensUsedToday").asLong())
                .isEqualTo(mine.path("totalTokens").asLong());
    }

    @Test
    void conversationOwnershipAndVerificationEvidenceStayPrivate() throws Exception {
        String owner = newUser();
        JsonNode r = ownerWithAnswer(owner);
        String id = r.path("conversationId").asText();
        String other = newUser();

        assertThat(send(get("/api/conversations/" + id), other, null).getStatus()).isEqualTo(404);
        assertThat(send(post("/api/conversations/" + id + "/clear"), other, null).getStatus()).isEqualTo(404);
        assertThat(send(delete("/api/conversations/" + id), other, null).getStatus()).isEqualTo(404);
        assertThat(chatRaw(other, id, QUESTION).getResponse().getStatus()).isEqualTo(404);
        // the admin token does not open another user's conversation either
        assertThat(send(get("/api/conversations/" + id), other, TOKEN).getStatus()).isEqualTo(404);

        JsonNode detail = json.readTree(body(get("/api/conversations/" + id), owner, null));
        assertThat(detail.path("messages").get(1).path("verification").path("claims").size()).isPositive();
    }
}
