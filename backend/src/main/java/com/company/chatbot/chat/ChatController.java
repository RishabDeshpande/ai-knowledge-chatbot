package com.company.chatbot.chat;

import com.company.chatbot.auth.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.CompletableFuture;

/**
 * POST /api/chat. Returns a {@link CompletableFuture}: Spring MVC completes the same HTTP request asynchronously, so
 * the servlet thread is released while the LLM is generating and the client still receives one ordinary JSON
 * response (the API contract is unchanged). The request is authenticated and rate-limited before it gets here.
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping
    public CompletableFuture<ChatResponse> chat(@Valid @RequestBody ChatRequest request, HttpServletRequest http) {
        return chatService.chatAsync(CurrentUser.require(http), request, true);
    }
}
