package com.wce.smartbot.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record ChatRequest(
        @NotBlank(message = "Question cannot be empty")
        @Size(max = 1000, message = "Question must be under 1000 characters")
        String question,

        /** Previous conversation turns for context (optional, max 20 items). */
        @Size(max = 20, message = "Conversation history cannot exceed 20 turns")
        List<@Valid ConversationTurn> history
) {
    /** A single user or assistant turn. */
    public record ConversationTurn(
            @Size(max = 20)
            String role,

            @Size(max = 4000)
            String content
    ) {}
}
