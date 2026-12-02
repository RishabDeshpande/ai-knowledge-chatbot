package com.company.chatbot.chat;

import com.company.chatbot.config.PipelineMode;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * @param conversationId optional; a new conversation is created when absent
 * @param message        the user's question
 * @param mode           optional override of the pipeline mode (BASELINE / OPTIMIZED)
 */
public record ChatRequest(
        @Pattern(regexp = "^[A-Za-z0-9-]{1,64}$", message = "conversationId has an invalid format") String conversationId,
        @NotBlank(message = "message must not be blank") @Size(max = 2000, message = "message must be at most 2000 characters") String message,
        PipelineMode mode) {
}
