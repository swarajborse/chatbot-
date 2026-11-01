package com.wce.smartbot.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record FeedbackRequest(
        @NotBlank(message = "question is required")
        @Size(max = 1000)
        String question,

        @NotBlank(message = "answer is required")
        @Size(max = 20_000)
        String answer,

        @NotBlank(message = "rating is required")
        @Pattern(regexp = "up|down", message = "rating must be 'up' or 'down'")
        String rating,

        @Size(max = 1000)
        String comment
) {}
