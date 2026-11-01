package com.wce.smartbot.controller;

import com.wce.smartbot.service.IngestionService;
import com.wce.smartbot.service.IngestionService.IngestionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * POST /api/ingest — triggers the knowledge-base ingestion pipeline.
 * Protected by a simple API-key header.
 */
@RestController
@RequestMapping("/api")
public class IngestController {

    private static final Logger log = LoggerFactory.getLogger(IngestController.class);

    private final IngestionService ingestionService;

    @Value("${app.ingestion.api-key:changeme}")
    private String ingestionApiKey;

    public IngestController(IngestionService ingestionService) {
        this.ingestionService = ingestionService;
    }

    public record IngestRequest(List<String> urls) {}

    @PostMapping("/ingest")
    public ResponseEntity<?> ingest(
            @RequestHeader(value = "X-Ingest-Key", required = false) String apiKey,
            @RequestBody(required = false) IngestRequest request) {

        // ── Auth check ──
        if (apiKey == null || !apiKey.equals(ingestionApiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Missing or invalid X-Ingest-Key header"));
        }

        // ── Already running? ──
        if (ingestionService.isIngestionInProgress()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Ingestion is already in progress"));
        }

        log.info("Ingestion triggered via API");

        try {
            List<String> urls = (request != null) ? request.urls() : null;
            IngestionResult result = ingestionService.ingest(urls);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Ingestion failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Ingestion failed: " + e.getMessage()));
        }
    }
}
