package com.company.chatbot.budget;

import com.company.chatbot.config.AiProperties;
import com.company.chatbot.token.CostCalculator;
import com.company.chatbot.usage.UsageRecordRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Per-user daily token and cost budget, computed from persisted usage records.
 * A limit of 0 or less disables that budget. Before each LLM call:
 * <ul>
 *   <li>block if today's usage already reached a limit;</li>
 *   <li>otherwise cap the output-token limit so that (estimated input + output) fits the remaining budget;</li>
 *   <li>block if less than {@code min-output-tokens} would remain.</li>
 * </ul>
 */
@Service
public class BudgetService {

    public static final String TOKEN_REASON = "DAILY_TOKEN_BUDGET_EXCEEDED";
    public static final String COST_REASON = "DAILY_COST_BUDGET_EXCEEDED";

    private final UsageRecordRepository usage;
    private final AiProperties properties;
    private final CostCalculator costs;

    public BudgetService(UsageRecordRepository usage, AiProperties properties, CostCalculator costs) {
        this.usage = usage;
        this.properties = properties;
        this.costs = costs;
    }

    public ZoneId zone() {
        String tz = properties.getBudget().getTimezone();
        return (tz == null || tz.isBlank()) ? ZoneId.systemDefault() : ZoneId.of(tz);
    }

    public Instant startOfToday() {
        return LocalDate.now(zone()).atStartOfDay(zone()).toInstant();
    }

    public BudgetStatus status(String userId) {
        Instant since = startOfToday();
        ZonedDateTime reset = LocalDate.now(zone()).plusDays(1).atStartOfDay(zone());
        return new BudgetStatus(userId, usage.sumTokensSince(userId, since),
                properties.getBudget().getMaxDailyTokensPerUser(), usage.sumCostSince(userId, since),
                properties.getBudget().getMaxDailyCostPerUser(), costs.currency(), reset.toOffsetDateTime().toString());
    }

    /** Quick check before any work is done (no estimate yet). */
    public BudgetDecision precheck(String userId, int requestedOutputTokens) {
        return check(userId, 0, requestedOutputTokens, null, false);
    }

    public BudgetDecision check(String userId, int estimatedInputTokens, int requestedOutputTokens, String model) {
        return check(userId, estimatedInputTokens, requestedOutputTokens, model, true);
    }

    private BudgetDecision check(String userId, int estimatedInput, int requestedOutput, String model, boolean reserve) {
        BudgetStatus s = status(userId);
        AiProperties.Budget b = properties.getBudget();
        boolean tokenLimit = b.getMaxDailyTokensPerUser() > 0;
        boolean costLimit = b.getMaxDailyCostPerUser() > 0;

        if (tokenLimit && s.tokensUsedToday() >= s.maxDailyTokens()) {
            return blocked(TOKEN_REASON, s);
        }
        if (costLimit && s.costUsedToday() >= s.maxDailyCost()) {
            return blocked(COST_REASON, s);
        }
        int allowedOutput = requestedOutput;
        if (reserve) {
            int minOutput = Math.min(b.getMinOutputTokens(), requestedOutput);
            if (tokenLimit) {
                long room = s.remainingTokens() - estimatedInput;
                if (room < minOutput) {
                    return projected(TOKEN_REASON, s, String.format("about %d tokens, but only %d remain",
                            estimatedInput + minOutput, s.remainingTokens()));
                }
                allowedOutput = (int) Math.min(allowedOutput, room);
            }
            if (costLimit) {
                double roomCost = s.remainingCost() - costs.cost(model, estimatedInput, 0);
                double outPrice = costs.priceFor(model).getOutputCostPer1kTokens();
                long affordable = outPrice > 0 ? (long) Math.floor(roomCost / outPrice * 1000)
                        : (roomCost > 0 ? Long.MAX_VALUE : 0);
                if (affordable < minOutput) {
                    return projected(COST_REASON, s, String.format("about %.6f %s, but only %.6f %s remain",
                            costs.cost(model, estimatedInput, minOutput), s.currency(), s.remainingCost(), s.currency()));
                }
                allowedOutput = (int) Math.min(allowedOutput, affordable);
            }
        }
        return new BudgetDecision(true, null, null, allowedOutput, s);
    }

    /** The limit is not reached yet, but this request would exceed it. */
    private BudgetDecision projected(String reason, BudgetStatus s, String need) {
        String kind = TOKEN_REASON.equals(reason) ? "token" : "cost";
        String msg = "This request would exceed your daily AI " + kind + " budget: it needs " + need
                + ". The request was not sent to the AI model. The budget resets at " + s.resetsAt() + ".";
        return new BudgetDecision(false, reason, msg, 0, s);
    }

    private BudgetDecision blocked(String reason, BudgetStatus s) {
        String msg = TOKEN_REASON.equals(reason)
                ? "Your daily AI token budget has been reached (" + s.tokensUsedToday() + " of " + s.maxDailyTokens()
                  + " tokens used today). The request was not sent to the AI model. The budget resets at " + s.resetsAt() + "."
                : String.format("Your daily AI cost budget has been reached (%.4f of %.4f %s used today). "
                  + "The request was not sent to the AI model. The budget resets at %s.",
                  s.costUsedToday(), s.maxDailyCost(), s.currency(), s.resetsAt());
        return new BudgetDecision(false, reason, msg, 0, s);
    }
}
