package com.company.chatbot.evaluation;

import com.company.chatbot.AbstractIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** With ADMIN_TOKEN configured, starting runs and the sweep need the token; reading results does not. */
@TestPropertySource(properties = "app.admin-token=eval-test-admin-token-0123456789")
class EvaluationAdminAuthTest extends AbstractIntegrationTest {

    private static final String TOKEN = "eval-test-admin-token-0123456789";

    @Test
    void adminOperationsRequireTheToken() throws Exception {
        String body = "{\"mode\":\"RETRIEVAL\",\"maxCases\":3}";
        for (String token : new String[]{null, "", "wrong"}) {
            var req = post("/api/evaluations/runs").contentType(MediaType.APPLICATION_JSON).content(body);
            var sweep = post("/api/evaluations/calibration/threshold-sweep");
            if (token != null) {
                req = req.header("X-Admin-Token", token);
                sweep = sweep.header("X-Admin-Token", token);
            }
            assertThat(mvc.perform(req).andReturn().getResponse().getStatus()).isEqualTo(403);
            assertThat(mvc.perform(sweep).andReturn().getResponse().getStatus()).isEqualTo(403);
        }

        var ok = mvc.perform(post("/api/evaluations/runs").header("X-Admin-Token", TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        assertThat(ok.getStatus()).isEqualTo(202);
        String id = json.readTree(ok.getContentAsString()).path("id").asText();
        assertThat(mvc.perform(post("/api/evaluations/calibration/threshold-sweep").header("X-Admin-Token", TOKEN))
                .andReturn().getResponse().getStatus()).isEqualTo(200);

        // reads are open
        JsonNode d;
        do {
            Thread.sleep(100);
            var r = mvc.perform(get("/api/evaluations/runs/" + id)).andReturn().getResponse();
            assertThat(r.getStatus()).isEqualTo(200);
            d = json.readTree(r.getContentAsString());
        } while ("RUNNING".equals(d.path("run").path("status").asText()));
        assertThat(d.path("run").path("status").asText()).isEqualTo("COMPLETED");
        assertThat(mvc.perform(get("/api/evaluations/runs")).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(mvc.perform(get("/api/evaluations/dataset")).andReturn().getResponse().getStatus()).isEqualTo(200);
        // the token never appears in any stored configuration
        assertThat(d.toString()).doesNotContain(TOKEN);
    }
}
