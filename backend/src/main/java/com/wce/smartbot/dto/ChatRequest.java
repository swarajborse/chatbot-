package com.wce.smartbot.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record ChatRequest(
        @NotBlank(message = "Question cannot be empty")
        @Size(max = 1000, message = "Question must be under 1000 characters")
        String question,

        /** Previous conversation turns for context (optional, max 10). */
        List<ConversationTurn> history
) {
    /** A single user ↔ assistant exchange. */
    public record ConversationTurn(String role, String content) {}
}
