package com.company.chatbot.web;

import com.company.chatbot.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Protects admin endpoints with X-Admin-Token when app.admin-token (ADMIN_TOKEN) is configured. */
@Component
public class AdminGuard {

    private final AppProperties properties;

    public AdminGuard(AppProperties properties) {
        this.properties = properties;
    }

    public void check(String token) {
        String expected = properties.getAdminToken();
        if (expected == null || expected.isBlank()) {
            return;
        }
        if (token == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "A valid X-Admin-Token header is required");
        }
    }

    public boolean enabled() {
        return properties.getAdminToken() != null && !properties.getAdminToken().isBlank();
    }
}
