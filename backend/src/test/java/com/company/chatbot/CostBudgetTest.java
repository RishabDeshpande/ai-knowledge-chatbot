package com.company.chatbot;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.token.CostCalculator;
import com.company.chatbot.usage.RequestStatus;
import com.company.chatbot.usage.UsageRecordRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Configurable pricing, per-request cost, and per-user daily token / cost budgets. */
class CostBudgetTest extends AbstractIntegrationTest {

    @Autowired AiProperties properties;
    @Autowired UsageRecordRepository usage;
    @Autowired CostCalculator costs;

    @AfterEach
    void restore() {
        properties.getPricing().setInputCostPer1kTokens(0.0);
        properties.getPricing().setOutputCostPer1kTokens(0.0);
        properties.getPricing().getModels().remove("cheap");
        properties.getBudget().setMaxDailyCostPerUser(0.10);
        properties.getBudget().setMaxDailyTokensPerUser(10000);
    }

    @Autowired com.company.chatbot.budget.BudgetService budgets;

    @Test
    void concurrentRequestsOfOneUserCannotOverspendTheBudgetTogether() throws Exception {
        // 10 requests of one user, all checked before any finishes (as with asynchronous processing): each reserves
        // its worst case (400 input + 400 output), so only 2 fit into 2,000 tokens instead of all 10 passing.
        properties.getBudget().setMaxDailyTokensPerUser(2000);
        String user = "budget-race-" + java.util.UUID.randomUUID();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<com.company.chatbot.budget.BudgetService.Checked>> results = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 10; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return budgets.checkAndReserve(user, 400, 400, "any-model");
                }));
            }
            go.countDown();
            java.util.List<com.company.chatbot.budget.BudgetService.Checked> allowed = new java.util.ArrayList<>();
            for (var f : results) {
                var c = f.get();
                if (c.decision().allowed()) {
                    allowed.add(c);
                }
            }
            long reserved = budgets.reservedTokens(user);
            assertThat(reserved).isLessThanOrEqualTo(2000);
            assertThat(allowed).hasSizeBetween(2, 3);   // the 3rd may pass with a smaller output allowance
            allowed.forEach(c -> budgets.release(c.reservation()));
            assertThat(budgets.reservedTokens(user)).isZero();
            assertThat(budgets.checkAndReserve(user, 400, 400, "any-model").decision().allowed()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reservationsAndSavedUsageTogetherNeverOverspendUnderConcurrency() throws Exception {
        // Each worker repeatedly: check + reserve, save a usage record of the reserved size (the worst case actually
        // spent), release. Saving and releasing race with other workers' checks; the saved total must never exceed
        // the daily limit, for any interleaving.
        properties.getBudget().setMaxDailyTokensPerUser(3000);
        int overspends = 0;
        for (int round = 0; round < 15; round++) {
            String user = "budget-stress-" + java.util.UUID.randomUUID();
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(12);
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            java.util.List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
            try {
                for (int t = 0; t < 12; t++) {
                    fs.add(pool.submit(() -> {
                        go.await();
                        for (int i = 0; i < 20; i++) {
                            var c = budgets.checkAndReserve(user, 100, 100, "any-model");
                            if (!c.decision().allowed()) {
                                return null;
                            }
                            try {
                                com.company.chatbot.usage.UsageRecord r = new com.company.chatbot.usage.UsageRecord();
                                r.setUserId(user);
                                r.setRequestId(java.util.UUID.randomUUID().toString());
                                r.setModel("any-model");
                                r.setProvider("local");
                                r.setMode("OPTIMIZED");
                                r.setUsageSource(com.company.chatbot.usage.UsageSource.ESTIMATED);
                                r.setStatus(RequestStatus.SUCCESS);
                                r.setInputTokens(100);
                                r.setOutputTokens((int) c.reservation().tokens() - 100);
                                r.setTotalTokens((int) c.reservation().tokens());
                                usage.save(r);
                            } finally {
                                budgets.release(c.reservation());
                            }
                        }
                        return null;
                    }));
                }
                go.countDown();
                for (var f : fs) {
                    f.get();
                }
            } finally {
                pool.shutdownNow();
            }
            long spent = usage.findByUserId(user).stream().mapToLong(com.company.chatbot.usage.UsageRecord::getTotalTokens).sum();
            if (spent > 3000) {
                overspends++;
            }
            assertThat(budgets.reservedTokens(user)).isZero();
        }
        assertThat(overspends).as("rounds whose saved usage exceeded the 3,000-token limit").isZero();
    }

    @Test
    void costUsesSeparateInputAndOutputPricesPer1kTokens() {
        properties.getPricing().setInputCostPer1kTokens(0.5);
        properties.getPricing().setOutputCostPer1kTokens(1.5);
        assertThat(costs.cost("any-model", 850, 120)).isCloseTo(0.425 + 0.18, within(1e-9));
        properties.getPricing().getModels().put("cheap", new AiProperties.Price(0.1, 0.2));
        assertThat(costs.cost("cheap", 1000, 1000)).isCloseTo(0.3, within(1e-9));
    }

    @Test
    void groqModelPricesAreConfiguredPerModel() {
        // per 1K tokens, from Groq's published per-1M prices ($0.33 in / $0.71 out for gpt-oss-120b)
        assertThat(costs.priceFor("openai/gpt-oss-120b").getInputCostPer1kTokens()).isEqualTo(0.00033);
        assertThat(costs.priceFor("openai/gpt-oss-120b").getOutputCostPer1kTokens()).isEqualTo(0.00071);
        assertThat(costs.priceFor("openai/gpt-oss-20b").getInputCostPer1kTokens()).isEqualTo(0.00017);
        // 1,000,000 input + 1,000,000 output tokens = $0.33 + $0.71
        assertThat(costs.cost("openai/gpt-oss-120b", 1_000_000, 1_000_000)).isCloseTo(1.04, within(1e-9));
        assertThat(costs.cost("openai/gpt-oss-120b", 850, 120)).isCloseTo(0.0002805 + 0.0000852, within(1e-12));
    }

    @Test
    void dailyCostBudgetBlocksTheLlmCallAndIsRecorded() throws Exception {
        properties.getPricing().setInputCostPer1kTokens(1.0);
        properties.getPricing().setOutputCostPer1kTokens(2.0);
        properties.getBudget().setMaxDailyCostPerUser(0.50);
        String user = newUser();

        JsonNode first = chat(user, null, "How many annual leave days are provided each year?");
        assertThat(first.path("status").asText()).isEqualTo("ANSWERED");
        double expected = first.path("usage").path("inputTokens").asInt() / 1000.0 * 1.0
                + first.path("usage").path("outputTokens").asInt() / 1000.0 * 2.0;
        assertThat(first.path("usage").path("estimatedCost").asDouble()).isCloseTo(expected, within(1e-6));

        JsonNode second = chat(user, first.path("conversationId").asText(), "How many sick leave days are provided?");
        assertThat(second.path("status").asText()).isEqualTo("BUDGET_EXCEEDED");
        assertThat(second.path("answer").asText()).contains("daily AI cost budget").contains("not sent to the AI model");
        assertThat(second.path("usage").path("totalTokens").asInt()).isZero();
        assertThat(usage.findByUserId(user)).filteredOn(r -> r.getStatus() == RequestStatus.BLOCKED_BUDGET)
                .singleElement().satisfies(r -> assertThat(r.getDetail()).isEqualTo("DAILY_COST_BUDGET_EXCEEDED"));
    }

    @Test
    void dailyTokenBudgetBlocksTheLlmCall() throws Exception {
        properties.getBudget().setMaxDailyTokensPerUser(500);
        String user = newUser();
        String conversation = null;
        JsonNode last = null;
        for (int i = 0; i < 6; i++) {
            last = chat(user, conversation, "What is the domestic hotel reimbursement limit?");
            conversation = last.path("conversationId").asText();
            if ("BUDGET_EXCEEDED".equals(last.path("status").asText())) {
                break;
            }
            assertThat(last.path("budget").path("tokensUsedToday").asLong()).isLessThanOrEqualTo(500);
        }
        assertThat(last.path("status").asText()).isEqualTo("BUDGET_EXCEEDED");
        assertThat(last.path("answer").asText()).contains("daily AI token budget").contains("not sent to the AI model");
        assertThat(usage.sumTokensSince(user, java.time.Instant.EPOCH)).isLessThanOrEqualTo(500);
    }

    @Test
    void reachedTokenBudgetBlocksEvenBeforeRetrieval() throws Exception {
        String user = newUser();
        com.company.chatbot.usage.UsageRecord used = new com.company.chatbot.usage.UsageRecord();
        used.setRequestId("seed");
        used.setUserId(user);
        used.setStatus(RequestStatus.SUCCESS);
        used.setTotalTokens(10000);
        usage.save(used);
        JsonNode r = chat(user, null, "How many sick leave days are provided?");
        assertThat(r.path("status").asText()).isEqualTo("BUDGET_EXCEEDED");
        assertThat(r.path("answer").asText()).contains("daily AI token budget has been reached (10000 of 10000");
    }
}
