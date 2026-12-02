package com.company.chatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/** Application-level (non-AI) settings bound from {@code app.*} and {@code rate-limit.*}. */
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private KnowledgeBase knowledgeBase = new KnowledgeBase();
    private List<String> corsAllowedOrigins = new ArrayList<>(List.of("http://localhost:8080"));
    /** When set, admin endpoints (re-index, optimization experiment) require header X-Admin-Token. */
    private String adminToken = "";
    private int maxMessageLength = 2000;

    public static class KnowledgeBase {
        /** Spring resource pattern or file-system directory containing the policy documents. */
        private String location = "classpath:knowledge-base/";
        /** File names that are never ingested (e.g. validation question sheets). */
        private List<String> exclude = new ArrayList<>(List.of("RAG_Validation_Questions.txt", "README_KNOWLEDGE_BASE.txt"));
        /** Regex patterns for boilerplate lines removed during cleaning. */
        private List<String> boilerplatePatterns = new ArrayList<>();
        private String validationQuestions = "classpath:validation/RAG_Validation_Questions.txt";

        public String getLocation() { return location; }
        public void setLocation(String location) { this.location = location; }
        public List<String> getExclude() { return exclude; }
        public void setExclude(List<String> exclude) { this.exclude = exclude; }
        public List<String> getBoilerplatePatterns() { return boilerplatePatterns; }
        public void setBoilerplatePatterns(List<String> boilerplatePatterns) { this.boilerplatePatterns = boilerplatePatterns; }
        public String getValidationQuestions() { return validationQuestions; }
        public void setValidationQuestions(String validationQuestions) { this.validationQuestions = validationQuestions; }
    }

    public KnowledgeBase getKnowledgeBase() { return knowledgeBase; }
    public void setKnowledgeBase(KnowledgeBase knowledgeBase) { this.knowledgeBase = knowledgeBase; }
    public List<String> getCorsAllowedOrigins() { return corsAllowedOrigins; }
    public void setCorsAllowedOrigins(List<String> corsAllowedOrigins) { this.corsAllowedOrigins = corsAllowedOrigins; }
    public String getAdminToken() { return adminToken; }
    public void setAdminToken(String adminToken) { this.adminToken = adminToken; }
    public int getMaxMessageLength() { return maxMessageLength; }
    public void setMaxMessageLength(int maxMessageLength) { this.maxMessageLength = maxMessageLength; }
}
