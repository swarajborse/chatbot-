package com.wce.smartbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wce.smartbot.dto.FeedbackRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Persists user feedback as JSON lines so it can be reviewed later
 * (e.g. {@code data/feedback.jsonl}).
 */
@Service
public class FeedbackService {

    private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path feedbackPath;

    public FeedbackService(@Value("${app.feedback.path:./data/feedback.jsonl}") String feedbackPath) {
        this.feedbackPath = Path.of(feedbackPath);
    }

    public synchronized void record(FeedbackRequest request) throws IOException {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("timestamp", Instant.now().toString());
        entry.put("rating", request.rating());
        entry.put("question", request.question());
        entry.put("answer", request.answer());
        if (request.comment() != null && !request.comment().isBlank()) {
            entry.put("comment", request.comment().trim());
        }

        if (feedbackPath.getParent() != null) {
            Files.createDirectories(feedbackPath.getParent());
        }
        String json = MAPPER.writeValueAsString(entry) + System.lineSeparator();
        Files.writeString(feedbackPath, json, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);

        log.info("Feedback recorded: {} for \"{}\"", request.rating(), request.question());
    }
}
