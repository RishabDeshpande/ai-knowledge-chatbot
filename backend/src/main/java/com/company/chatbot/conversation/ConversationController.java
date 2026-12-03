package com.company.chatbot.conversation;

import com.company.chatbot.usage.UsageRecord;
import com.company.chatbot.usage.UsageService;
import com.company.chatbot.auth.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/conversations")
public class ConversationController {

    private final ConversationService service;
    private final UsageService usage;

    public ConversationController(ConversationService service, UsageService usage) {
        this.service = service;
        this.usage = usage;
    }

    public record ConversationSummaryDto(String id, String title, String createdAt, String updatedAt, long messageCount) { }

    public record MessageDto(Long id, String role, String content, String status, List<String> sources,
                             Integer inputTokens, Integer outputTokens, Integer totalTokens, Double estimatedCost,
                             String requestId, String createdAt,
                             @com.fasterxml.jackson.annotation.JsonRawValue String verification) { }

    public record ConversationUsageDto(long requests, long inputTokens, long outputTokens, long totalTokens, double estimatedCost) { }

    public record ConversationDetailDto(String id, String title, String createdAt, String updatedAt, String memorySummary,
                                        List<MessageDto> messages, ConversationUsageDto usage) { }

    public record CreateRequest(String title) { }

    @PostMapping
    public ResponseEntity<ConversationDetailDto> create(@RequestBody(required = false) CreateRequest body, HttpServletRequest http) {
        Conversation c = service.create(CurrentUser.require(http), body == null ? null : body.title());
        return ResponseEntity.status(HttpStatus.CREATED).body(detail(c));
    }

    @GetMapping
    public List<ConversationSummaryDto> list(HttpServletRequest http) {
        return service.list(CurrentUser.require(http)).stream()
                .map(c -> new ConversationSummaryDto(c.getId(), c.getTitle(), c.getCreatedAt().toString(),
                        c.getUpdatedAt().toString(), service.messageCount(c.getId())))
                .toList();
    }

    @GetMapping("/{id}")
    public ConversationDetailDto get(@PathVariable String id, HttpServletRequest http) {
        return detail(service.get(id, CurrentUser.require(http)));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id, HttpServletRequest http) {
        service.delete(id, CurrentUser.require(http));
        return Map.of("deleted", true, "conversationId", id);
    }

    @PostMapping("/{id}/clear")
    public ConversationDetailDto clear(@PathVariable String id, HttpServletRequest http) {
        return detail(service.clear(id, CurrentUser.require(http)));
    }

    private ConversationDetailDto detail(Conversation c) {
        List<MessageDto> messages = service.messages(c.getId()).stream()
                .map(m -> new MessageDto(m.getId(), m.getRole().name(), m.getContent(), m.getStatus(), m.sourceList(),
                        m.getInputTokens(), m.getOutputTokens(), m.getTotalTokens(), m.getEstimatedCost(),
                        m.getRequestId(), m.getCreatedAt().toString(), m.getVerificationJson()))
                .toList();
        List<UsageRecord> records = usage.forConversation(c.getId());
        ConversationUsageDto u = new ConversationUsageDto(records.size(),
                records.stream().mapToLong(UsageRecord::getInputTokens).sum(),
                records.stream().mapToLong(UsageRecord::getOutputTokens).sum(),
                records.stream().mapToLong(UsageRecord::getTotalTokens).sum(),
                Math.round(records.stream().mapToDouble(UsageRecord::getEstimatedCost).sum() * 1e8) / 1e8);
        return new ConversationDetailDto(c.getId(), c.getTitle(), c.getCreatedAt().toString(), c.getUpdatedAt().toString(),
                c.getSummary(), messages, u);
    }
}
