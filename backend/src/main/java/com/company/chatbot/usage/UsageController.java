package com.company.chatbot.usage;

import com.company.chatbot.budget.BudgetService;
import com.company.chatbot.budget.BudgetStatus;
import com.company.chatbot.web.ClientIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/usage")
public class UsageController {

    private final UsageService usage;
    private final BudgetService budgets;

    public UsageController(UsageService usage, BudgetService budgets) {
        this.usage = usage;
        this.budgets = budgets;
    }

    /** Aggregated usage. scope=all (default) for the whole application, scope=me for the calling user. */
    @GetMapping
    public UsageSummary summary(@RequestParam(defaultValue = "all") String scope, HttpServletRequest http) {
        return usage.summary("me".equalsIgnoreCase(scope) ? ClientIdentity.resolve(http) : null);
    }

    /** Individual request records, newest first. */
    @GetMapping("/records")
    public List<UsageRecord> records(@RequestParam(defaultValue = "all") String scope,
                                     @RequestParam(defaultValue = "50") int limit, HttpServletRequest http) {
        return usage.recent("me".equalsIgnoreCase(scope) ? ClientIdentity.resolve(http) : null, limit);
    }

    /** Today's budget consumption for the calling user. */
    @GetMapping("/budget")
    public BudgetStatus budget(HttpServletRequest http) {
        return budgets.status(ClientIdentity.resolve(http));
    }
}
