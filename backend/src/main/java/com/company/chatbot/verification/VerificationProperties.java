package com.company.chatbot.verification;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Claim-level evidence verification ({@code ai.verification}). The verifier is deterministic and local: it makes no
 * LLM call and sends nothing anywhere, so it adds no token cost.
 */
@ConfigurationProperties(prefix = "ai.verification")
public class VerificationProperties {

    public enum Policy {
        /** Do not verify. */
        OFF,
        /** Verify and report per-claim results; never change the answer text. */
        ANNOTATE,
        /**
         * Verify; append a note naming every statement that is not fully supported (contradicted, with the
         * conflicting evidence; unsupported; partly supported; not checkable), and withhold the answer only when every
         * factual claim contradicts the retrieved evidence.
         */
        QUALIFY
    }

    private Policy policy = Policy.QUALIFY;
    /** Claims beyond this are reported as UNVERIFIABLE ("not checked") to bound the work per answer. */
    private int maxClaims = 25;
    /** Longer answers are verified on their first this-many characters; the rest is reported as not checked. */
    private int maxAnswerChars = 6000;
    /** Minimum importance-weighted term coverage for SUPPORTED (with all quantities matching). */
    private double supportCoverage = 0.75;
    /** Minimum coverage for PARTIALLY_SUPPORTED. */
    private double partialCoverage = 0.5;
    /** Minimum coverage before a conflicting number or negation is treated as a CONTRADICTION. */
    private double contradictionCoverage = 0.6;

    public Policy getPolicy() { return policy; }
    public void setPolicy(Policy policy) { this.policy = policy; }
    public int getMaxClaims() { return maxClaims; }
    public void setMaxClaims(int maxClaims) { this.maxClaims = maxClaims; }
    public int getMaxAnswerChars() { return maxAnswerChars; }
    public void setMaxAnswerChars(int maxAnswerChars) { this.maxAnswerChars = maxAnswerChars; }
    public double getSupportCoverage() { return supportCoverage; }
    public void setSupportCoverage(double supportCoverage) { this.supportCoverage = supportCoverage; }
    public double getPartialCoverage() { return partialCoverage; }
    public void setPartialCoverage(double partialCoverage) { this.partialCoverage = partialCoverage; }
    public double getContradictionCoverage() { return contradictionCoverage; }
    public void setContradictionCoverage(double contradictionCoverage) { this.contradictionCoverage = contradictionCoverage; }
}
