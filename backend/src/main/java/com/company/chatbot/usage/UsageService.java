package com.company.chatbot.usage;

import com.company.chatbot.budget.BudgetService;
import com.company.chatbot.conversation.Conversation;
import com.company.chatbot.conversation.ConversationRepository;
import com.company.chatbot.token.CostCalculator;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class UsageService {

    private final UsageRecordRepository repository;
    private final ConversationRepository conversations;
    private final CostCalculator costs;
    private final BudgetService budgets;

    public UsageService(UsageRecordRepository repository, ConversationRepository conversations, CostCalculator costs,
                        BudgetService budgets) {
        this.repository = repository;
        this.conversations = conversations;
        this.costs = costs;
        this.budgets = budgets;
    }

    public UsageRecord save(UsageRecord record) {
        return repository.save(record);
    }

    public void recordRateLimited(String userId) {
        recordRateLimited(userId, "Rejected by per-minute rate limit");
    }

    public void recordRateLimited(String userId, String detail) {
        UsageRecord r = new UsageRecord();
        r.setRequestId(UUID.randomUUID().toString());
        r.setUserId(userId);
        r.setStatus(RequestStatus.RATE_LIMITED);
        r.setUsageSource(UsageSource.NONE);
        r.setDetail(detail);
        repository.save(r);
    }

    public List<UsageRecord> recent(String userIdOrNull, int limit) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        return userIdOrNull == null ? repository.findAllByOrderByIdDesc(page)
                : repository.findByUserIdOrderByIdDesc(userIdOrNull, page);
    }

    public List<UsageRecord> forConversation(String conversationId) {
        return repository.findByConversationIdOrderByIdAsc(conversationId);
    }

    public UsageSummary summary(String userIdOrNull) {
        List<UsageRecord> records = userIdOrNull == null ? repository.findAll() : repository.findByUserId(userIdOrNull);
        return summarise(userIdOrNull == null ? "all" : "user:" + userIdOrNull, records);
    }

    UsageSummary summarise(String scope, List<UsageRecord> records) {
        long in = 0, out = 0, total = 0, sys = 0, q = 0, hist = 0, ctx = 0, latency = 0, actual = 0, estimated = 0;
        double cost = 0;
        Map<RequestStatus, Long> byStatus = new EnumMap<>(RequestStatus.class);
        for (RequestStatus s : RequestStatus.values()) {
            byStatus.put(s, 0L);
        }
        List<UsageRecord> llmCalls = new ArrayList<>();
        for (UsageRecord r : records) {
            in += r.getInputTokens();
            out += r.getOutputTokens();
            total += r.getTotalTokens();
            cost += r.getEstimatedCost();
            sys += r.getSystemTokens();
            q += r.getQuestionTokens();
            hist += r.getHistoryTokens();
            ctx += r.getContextTokens();
            byStatus.merge(r.getStatus(), 1L, Long::sum);
            if (r.getUsageSource() == UsageSource.ACTUAL) {
                actual++;
            } else if (r.getUsageSource() == UsageSource.ESTIMATED) {
                estimated++;
            }
            if (r.getStatus() == RequestStatus.SUCCESS) {
                llmCalls.add(r);
                latency += r.getLatencyMs();
            }
        }
        int n = llmCalls.size();
        UsageSummary.Averages averages = new UsageSummary.Averages(
                avg(llmCalls, UsageRecord::getInputTokens), avg(llmCalls, UsageRecord::getOutputTokens),
                avg(llmCalls, UsageRecord::getTotalTokens),
                n == 0 ? 0 : round(llmCalls.stream().mapToDouble(UsageRecord::getEstimatedCost).sum() / n, 8),
                avg(llmCalls, UsageRecord::getContextTokens), avg(llmCalls, UsageRecord::getHistoryTokens),
                n == 0 ? 0 : round((double) latency / n, 1));

        Map<String, Long> statusOut = new LinkedHashMap<>();
        byStatus.forEach((k, v) -> statusOut.put(k.name(), v));

        return new UsageSummary(scope, records.size(), in, out, total, round(cost, 8), costs.currency(), statusOut,
                averages, new UsageSummary.Breakdown(sys, q, hist, ctx, out),
                group(llmOnly(records), r -> r.getModel() == null ? "unknown" : r.getModel()),
                group(llmOnly(records), r -> r.getMode() == null ? "unknown" : r.getMode()),
                daily(records), topConversations(records), actual, estimated);
    }

    private static List<UsageRecord> llmOnly(List<UsageRecord> records) {
        return records.stream().filter(r -> r.getStatus() == RequestStatus.SUCCESS || r.getStatus() == RequestStatus.ERROR).toList();
    }

    private List<UsageSummary.Group> group(List<UsageRecord> records, Function<UsageRecord, String> key) {
        Map<String, List<UsageRecord>> groups = records.stream().collect(Collectors.groupingBy(key, TreeMap::new, Collectors.toList()));
        List<UsageSummary.Group> out = new ArrayList<>();
        groups.forEach((k, list) -> out.add(new UsageSummary.Group(k, list.size(),
                list.stream().mapToLong(UsageRecord::getInputTokens).sum(),
                list.stream().mapToLong(UsageRecord::getOutputTokens).sum(),
                list.stream().mapToLong(UsageRecord::getTotalTokens).sum(),
                round(list.stream().mapToDouble(UsageRecord::getEstimatedCost).sum(), 8))));
        return out;
    }

    private List<UsageSummary.Daily> daily(List<UsageRecord> records) {
        ZoneId zone = budgets.zone();
        Map<LocalDate, List<UsageRecord>> byDay = records.stream()
                .collect(Collectors.groupingBy(r -> LocalDate.ofInstant(r.getCreatedAt(), zone), TreeMap::new, Collectors.toList()));
        List<UsageSummary.Daily> out = new ArrayList<>();
        byDay.forEach((day, list) -> out.add(new UsageSummary.Daily(day.toString(), list.size(),
                list.stream().filter(r -> r.getStatus() == RequestStatus.BLOCKED_BUDGET || r.getStatus() == RequestStatus.RATE_LIMITED).count(),
                list.stream().mapToLong(UsageRecord::getInputTokens).sum(),
                list.stream().mapToLong(UsageRecord::getOutputTokens).sum(),
                list.stream().mapToLong(UsageRecord::getTotalTokens).sum(),
                round(list.stream().mapToDouble(UsageRecord::getEstimatedCost).sum(), 8))));
        return out;
    }

    private List<UsageSummary.ConversationUsage> topConversations(List<UsageRecord> records) {
        Map<String, List<UsageRecord>> byConv = records.stream().filter(r -> r.getConversationId() != null)
                .collect(Collectors.groupingBy(UsageRecord::getConversationId));
        Map<String, String> titles = conversations.findAllById(byConv.keySet()).stream()
                .collect(Collectors.toMap(Conversation::getId, c -> c.getTitle() == null ? "" : c.getTitle()));
        return byConv.entrySet().stream()
                .map(e -> new UsageSummary.ConversationUsage(e.getKey(), titles.getOrDefault(e.getKey(), "(deleted conversation)"),
                        e.getValue().size(), e.getValue().stream().mapToLong(UsageRecord::getTotalTokens).sum(),
                        round(e.getValue().stream().mapToDouble(UsageRecord::getEstimatedCost).sum(), 8)))
                .sorted(Comparator.comparingLong(UsageSummary.ConversationUsage::totalTokens).reversed())
                .limit(10)
                .toList();
    }

    private static double avg(List<UsageRecord> list, java.util.function.ToIntFunction<UsageRecord> f) {
        return list.isEmpty() ? 0 : round(list.stream().mapToInt(f).average().orElse(0), 1);
    }

    static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }
}
