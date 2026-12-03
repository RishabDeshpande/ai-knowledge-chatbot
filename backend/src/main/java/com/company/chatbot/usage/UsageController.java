package com.company.chatbot.usage;

import com.company.chatbot.budget.BudgetService;
import com.company.chatbot.budget.BudgetStatus;
import com.company.chatbot.web.AdminGuard;
import com.company.chatbot.web.ApiException;
import com.company.chatbot.auth.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/usage")
public class UsageController {

    private final UsageService usage;
    private final BudgetService budgets;
    private final AdminGuard adminGuard;

    public UsageController(UsageService usage, BudgetService budgets, AdminGuard adminGuard) {
        this.usage = usage;
        this.budgets = budgets;
        this.adminGuard = adminGuard;
    }

    /**
     * Aggregated usage. scope=me (default): the calling user's own usage. scope=all: every user's usage (user and
     * conversation ids, conversation titles), so it requires a configured ADMIN_TOKEN and a valid X-Admin-Token.
     */
    @GetMapping
    public UsageSummary summary(@RequestParam(defaultValue = "me") String scope,
                                @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                HttpServletRequest http) {
        return usage.summary(owner(scope, token, http));
    }

    /** Individual request records, newest first; same scope rules as {@link #summary}. */
    @GetMapping("/records")
    public List<UsageRecord> records(@RequestParam(defaultValue = "me") String scope,
                                     @RequestParam(defaultValue = "50") int limit,
                                     @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                     HttpServletRequest http) {
        return usage.recent(owner(scope, token, http), limit);
    }

    /** The user whose records may be read, or null for all users (admin only). */
    private String owner(String scope, String token, HttpServletRequest http) {
        if (!"all".equalsIgnoreCase(scope)) {
            return CurrentUser.require(http);
        }
        if (!adminGuard.enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ANALYTICS_REQUIRE_ADMIN_TOKEN",
                    "All-users analytics are disabled until ADMIN_TOKEN is configured");
        }
        adminGuard.check(token);
        return null;
    }

    /** Today's budget consumption for the calling user. */
    @GetMapping("/budget")
    public BudgetStatus budget(HttpServletRequest http) {
        return budgets.status(CurrentUser.require(http));
    }
}
