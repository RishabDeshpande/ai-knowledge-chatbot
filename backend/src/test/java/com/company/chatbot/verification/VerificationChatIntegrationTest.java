package com.company.chatbot.verification;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.llm.LlmClient;
import com.company.chatbot.llm.LlmMessage;
import com.company.chatbot.llm.LlmRequest;
import com.company.chatbot.llm.LlmResponse;
import com.company.chatbot.llm.PromptBuilderConstants;
import com.company.chatbot.usage.UsageRecord;
import com.company.chatbot.usage.UsageRecordRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Claim verification through the real chat pipeline (retrieval, prompt, parser, persistence, API), with a scripted
 * LLM standing in for the provider so the model's answer is fixed and no network call is made.
 */
@Import(VerificationChatIntegrationTest.ScriptedLlmConfig.class)
class VerificationChatIntegrationTest extends AbstractIntegrationTest {

    static final AtomicReference<String> SCRIPT = new AtomicReference<>();
    static final AtomicReference<LlmRequest> LAST = new AtomicReference<>();

    @TestConfiguration
    static class ScriptedLlmConfig {
        @Bean
        @Primary
        LlmClient scriptedLlm() {
            return new LlmClient() {
                @Override public LlmResponse complete(LlmRequest request) {
                    LAST.set(request);
                    return new LlmResponse(SCRIPT.get(), 300, 40, 340, "scripted-model", "scripted", "stop");
                }
                @Override public String provider() { return "scripted"; }
                @Override public String configurationProblem() { return null; }
            };
        }
    }

    @Autowired UsageRecordRepository usageRecords;
    @MockitoSpyBean ClaimVerifier verifier;

    @AfterEach
    void clear() {
        SCRIPT.set(null);
    }

    @Test
    void verifiedAnswerIsUnchangedAndTraceable() throws Exception {
        SCRIPT.set("Eligible employees receive 24 working days of annual leave per calendar year.\nSources: Leave_Policy.txt");
        JsonNode r = chat(newUser(), null, "How many days of annual leave do I get?");
        assertThat(r.path("status").asText()).isEqualTo("ANSWERED");
        assertThat(r.path("answer").asText()).isEqualTo("Eligible employees receive 24 working days of annual leave per calendar year.");
        JsonNode v = r.path("verification");
        assertThat(v.path("status").asText()).isEqualTo("VERIFIED");
        assertThat(v.path("action").asText()).isEqualTo("NONE");
        assertThat(v.path("method").asText()).contains("not semantic");
        JsonNode claim = v.path("claims").get(0);
        assertThat(claim.path("outcome").asText()).isEqualTo("SUPPORTED");
        assertThat(claim.path("evidence").get(0).path("source").asText()).isEqualTo("Leave_Policy.txt");
        assertThat(claim.path("evidence").get(0).path("section").asText()).isEqualTo("Annual Leave");
        assertThat(claim.path("evidence").get(0).path("chunkId").asText()).isNotBlank();
        assertThat(claim.path("citedSource").asBoolean()).isTrue();
        // the cited passage and the claim's evidence are the same chunk
        assertThat(r.path("citations").get(0).path("section").asText()).isEqualTo("Annual Leave");
        assertThat(v.has("originalAnswer")).isFalse();

        UsageRecord u = usageRecords.findAll().stream()
                .filter(x -> x.getRequestId().equals(r.path("requestId").asText())).findFirst().orElseThrow();
        assertThat(u.getVerificationStatus()).isEqualTo("VERIFIED");
        assertThat(u.getClaimsTotal()).isEqualTo(1);
        assertThat(u.getClaimsSupported()).isEqualTo(1);
        assertThat(u.getClaimsFlagged()).isZero();
        assertThat(u.getDetail()).contains("verification=VERIFIED");
    }

    @Test
    void wrongAnswerIsWithheldAndNotPresentedAsFact() throws Exception {
        SCRIPT.set("Eligible employees receive 30 working days of annual leave per calendar year.\nSources: Leave_Policy.txt");
        String user = newUser();
        JsonNode r = chat(user, null, "How many days of annual leave do I get?");
        assertThat(r.path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(r.path("answer").asText()).startsWith(PromptBuilderConstants.NOT_FOUND).doesNotContain("30");
        assertThat(r.path("sources")).isEmpty();
        assertThat(r.path("citations")).isEmpty();
        JsonNode v = r.path("verification");
        assertThat(v.path("status").asText()).isEqualTo("CONTRADICTED");
        assertThat(v.path("action").asText()).isEqualTo("WITHHELD");
        assertThat(v.path("claims").get(0).path("explanation").asText()).contains("24").contains("30");

        // stored with the message, visible to its owner after a reload
        JsonNode history = json.readTree(mvc.perform(get("/api/conversations/" + r.path("conversationId").asText())
                .with(as(user))).andReturn().getResponse().getContentAsString());
        JsonNode assistant = history.path("messages").get(1);
        assertThat(assistant.path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(assistant.path("verification").path("action").asText()).isEqualTo("WITHHELD");
    }

    @Test
    void partlyWrongAnswerIsQualifiedAndTheNoteIsNotReplayedAsHistory() throws Exception {
        SCRIPT.set("Eligible employees receive 24 working days of annual leave per calendar year. "
                + "Unused leave is paid out in cash at the end of the year.\nSources: Leave_Policy.txt");
        String user = newUser();
        JsonNode r = chat(user, null, "How many days of annual leave do I get?");
        assertThat(r.path("status").asText()).isEqualTo("ANSWERED");
        String answer = r.path("answer").asText();
        assertThat(answer).startsWith("Eligible employees receive 24 working days")
                .contains("Verification note").contains("paid out in cash");
        assertThat(r.path("verification").path("action").asText()).isEqualTo("QUALIFIED");
        assertThat(r.path("verification").path("status").asText()).isEqualTo("PARTIALLY_VERIFIED");
        assertThat(r.path("sources").get(0).asText()).isEqualTo("Leave_Policy.txt");

        SCRIPT.set("Up to 5 unused annual leave days may be carried into the following calendar year.\nSources: Leave_Policy.txt");
        chat(user, r.path("conversationId").asText(), "Can I carry them forward?");
        List<LlmMessage> sent = LAST.get().messages();
        assertThat(sent.stream().filter(m -> m.role().equals("assistant")).map(LlmMessage::content))
                .singleElement().satisfies(c -> assertThat(c).doesNotContain("Verification note").contains("24 working days"));
    }

    @Test
    void claimsAreVisibleOnlyToTheConversationOwner() throws Exception {
        SCRIPT.set("Eligible employees receive 24 working days of annual leave per calendar year.\nSources: Leave_Policy.txt");
        String user = newUser();
        JsonNode r = chat(user, null, "How many days of annual leave do I get?");
        String id = r.path("conversationId").asText();
        mvc.perform(get("/api/conversations/" + id).with(as(newUser()))).andExpect(status().isNotFound());
        // another user's usage listing does not reveal the conversation (audit finding S1)
        String others = mvc.perform(get("/api/usage/records").with(as(newUser())))
                .andReturn().getResponse().getContentAsString();
        assertThat(others).doesNotContain(id);
        // usage records carry only the verification summary, never claim or evidence text
        String records = mvc.perform(get("/api/usage/records").with(as(user)))
                .andReturn().getResponse().getContentAsString();
        assertThat(records).contains("verificationStatus").doesNotContain("\"claims\"").doesNotContain("evidence");
    }

    @Test
    void verifierFailureNeverBreaksTheChat() throws Exception {
        doThrow(new IllegalStateException("verifier bug")).when(verifier).verify(any(), any(), any(), anyBoolean());
        SCRIPT.set("Eligible employees receive 24 working days of annual leave per calendar year.\nSources: Leave_Policy.txt");
        JsonNode r = chat(newUser(), null, "How many days of annual leave do I get?");
        assertThat(r.path("status").asText()).isEqualTo("ANSWERED");
        assertThat(r.path("answer").asText()).startsWith("Eligible employees receive 24").contains(VerificationPolicy.ERROR_NOTE);
        assertThat(r.path("verification").path("status").asText()).isEqualTo("ERROR");
        assertThat(r.path("citations")).isNotEmpty();
    }

    @Test
    void notFoundAnswersAreNotVerified() throws Exception {
        SCRIPT.set(PromptBuilderConstants.NOT_FOUND);
        JsonNode r = chat(newUser(), null, "How many days of annual leave do I get?");
        assertThat(r.path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(r.path("verification").isNull() || r.path("verification").isMissingNode()).isTrue();
    }
}
