package com.company.chatbot.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AppProperties appProperties;

    public WebConfig(AppProperties appProperties) {
        this.appProperties = appProperties;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // The session cookie is sent cross-origin (UI served from another port of the same site) only to the
        // explicitly listed origins; a wildcard entry never gets credentials.
        boolean credentials = !appProperties.getCorsAllowedOrigins().contains("*");
        registry.addMapping("/api/**")
                .allowedOrigins(appProperties.getCorsAllowedOrigins().toArray(String[]::new))
                .allowCredentials(credentials)
                .allowedMethods("GET", "POST", "DELETE", "OPTIONS")
                .allowedHeaders("Content-Type", "X-Admin-Token")
                .exposedHeaders("X-RateLimit-Limit", "X-RateLimit-Remaining", "Retry-After")
                .maxAge(3600);
    }
}
