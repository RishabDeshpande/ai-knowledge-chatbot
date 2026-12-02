package com.company.chatbot;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Default test context: no ADMIN_TOKEN configured. Other admin endpoints are open in that mode (local development),
 * but the backup endpoint must stay closed, whatever token is sent, because it exports every user's conversations.
 */
class BackupRequiresAdminTokenTest extends AbstractIntegrationTest {

    @Test
    void backupIsRefusedWhenNoAdminTokenIsConfigured() throws Exception {
        for (String token : new String[]{null, "", "anything"}) {
            var req = post("/api/admin/backup");
            if (token != null) {
                req = req.header("X-Admin-Token", token);
            }
            MockHttpServletResponse r = mvc.perform(req).andReturn().getResponse();
            assertThat(r.getStatus()).isEqualTo(403);
            assertThat(json.readTree(r.getContentAsString()).path("error").asText()).isEqualTo("BACKUP_REQUIRES_ADMIN_TOKEN");
            assertThat(r.getContentType()).doesNotContain("gzip");
        }
    }
}
