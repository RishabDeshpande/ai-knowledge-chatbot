package com.company.chatbot;

import com.company.chatbot.experiment.OptimizationExperimentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the required baseline-vs-optimized experiment over the 20 supplied validation questions. */
class OptimizationExperimentTest extends AbstractIntegrationTest {

    @Autowired OptimizationExperimentService experiments;

    @Test
    void optimizedModeUsesFewerTokensWithoutLosingAccuracy() {
        OptimizationExperimentService.ExperimentReport r = experiments.run();
        assertThat(r.baseline().requests()).isEqualTo(20);
        assertThat(r.optimized().requests()).isEqualTo(20);
        assertThat(r.optimized().avgInputTokens()).isLessThan(r.baseline().avgInputTokens());
        assertThat(r.optimized().avgHistoryTokens()).isLessThan(r.baseline().avgHistoryTokens());
        assertThat(r.comparison().totalTokenReductionPct()).isGreaterThan(50.0);
        assertThat(r.optimized().correctNotFound()).isEqualTo(3);
        assertThat(r.optimized().correctAnswers()).isGreaterThanOrEqualTo(r.baseline().correctAnswers());
        assertThat(r.optimized().correctAnswers()).isEqualTo(20);
        System.out.printf("EXPERIMENT baseline avg in/out/total=%.1f/%.1f/%.1f correct=%d | optimized=%.1f/%.1f/%.1f correct=%d | reduction total=%.1f%%%n",
                r.baseline().avgInputTokens(), r.baseline().avgOutputTokens(), r.baseline().avgTotalTokens(), r.baseline().correctAnswers(),
                r.optimized().avgInputTokens(), r.optimized().avgOutputTokens(), r.optimized().avgTotalTokens(), r.optimized().correctAnswers(),
                r.comparison().totalTokenReductionPct());
    }
}
