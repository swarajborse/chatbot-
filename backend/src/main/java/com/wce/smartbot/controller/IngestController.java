package com.wce.smartbot.controller;

import com.wce.smartbot.service.IngestionService;
import com.wce.smartbot.service.IngestionService.IngestionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ingestion endpoints — all protected by the {@code X-Ingest-Key} header.
 *
 * <ul>
 *   <li>{@code POST /api/ingest} — runs full website crawl-and-ingest by default (when {@code urls}
 *       is omitted and {@code app.ingestion.default-crawl=true}), or ingests specific {@code urls}.</li>
 *   <li>{@code POST /api/ingest/crawl} — explicitly crawls from a seed URL and ingests HTML + PDFs.</li>
 *   <li>{@code GET /api/ingest/status} — reports whether ingestion is running and last run summary.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api")
public class IngestController {

    private static final Logger log = LoggerFactory.getLogger(IngestController.class);

    private final IngestionService ingestionService;

    @Value("${app.ingestion.api-key:changeme}")
    private String ingestionApiKey;

    @Value("${app.ingestion.crawl-max-pages:500}")
    private int defaultMaxPages;

    @Value("${app.ingestion.crawl-max-depth:5}")
    private int defaultMaxDepth;

    @Value("${app.ingestion.default-crawl:true}")
    private boolean defaultCrawl;

    public IngestController(IngestionService ingestionService) {
        this.ingestionService = ingestionService;
    }

    /* ─── Request bodies ────────────────────────────────────────────────── */

    public record IngestRequest(List<String> urls, Boolean incremental, Boolean crawl) {}

    public record CrawlRequest(String seed, Integer maxPages, Integer maxDepth, Boolean incremental) {}

    /* ─── POST /api/ingest ──────────────────────────────────────────────── */

    @PostMapping("/ingest")
    public ResponseEntity<?> ingest(
            @RequestHeader(value = "X-Ingest-Key", required = false) String apiKey,
            @RequestBody(required = false) IngestRequest request) {

        ResponseEntity<?> authError = checkAuth(apiKey);
        if (authError != null) return authError;

        if (ingestionService.isIngestionInProgress()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Ingestion is already in progress"));
        }

        List<String> urls = (request != null) ? request.urls() : null;
        boolean incremental = request != null && Boolean.TRUE.equals(request.incremental());
        boolean shouldCrawl = (urls == null || urls.isEmpty())
                && (request != null && request.crawl() != null ? request.crawl() : defaultCrawl);

        log.info("Ingestion triggered via API (crawl={}, incremental={}, explicitUrls={})",
                shouldCrawl, incremental, urls != null ? urls.size() : 0);

        try {
            IngestionResult result = shouldCrawl
                    ? ingestionService.crawlAndIngest("/", defaultMaxPages, defaultMaxDepth, incremental)
                    : ingestionService.ingest(urls, incremental);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Ingestion failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Ingestion failed: " + e.getMessage()));
        }
    }

    /* ─── POST /api/ingest/crawl ────────────────────────────────────────── */

    @PostMapping("/ingest/crawl")
    public ResponseEntity<?> crawlAndIngest(
            @RequestHeader(value = "X-Ingest-Key", required = false) String apiKey,
            @RequestBody(required = false) CrawlRequest request) {

        ResponseEntity<?> authError = checkAuth(apiKey);
        if (authError != null) return authError;

        if (ingestionService.isIngestionInProgress()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Ingestion is already in progress"));
        }

        String seed = (request != null && request.seed() != null && !request.seed().isBlank())
                ? request.seed() : "/";
        int maxPages = (request != null && request.maxPages() != null && request.maxPages() > 0)
                ? Math.min(request.maxPages(), defaultMaxPages)
                : defaultMaxPages;
        int maxDepth = (request != null && request.maxDepth() != null && request.maxDepth() > 0)
                ? Math.min(request.maxDepth(), defaultMaxDepth)
                : defaultMaxDepth;
        boolean incremental = request != null && Boolean.TRUE.equals(request.incremental());

        log.info("Crawl-and-ingest triggered via API: seed={}, maxPages={}, maxDepth={}, incremental={}",
                seed, maxPages, maxDepth, incremental);

        try {
            IngestionResult result = ingestionService.crawlAndIngest(seed, maxPages, maxDepth, incremental);
            return ResponseEntity.ok(Map.of(
                    "crawledPages", result.pagesScraped() + result.pagesCachedHit(),
                    "ingestionResult", result
            ));
        } catch (Exception e) {
            log.error("Crawl-and-ingest failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Crawl-and-ingest failed: " + e.getMessage()));
        }
    }

    /* ─── GET /api/ingest/status ────────────────────────────────────────── */

    @GetMapping("/ingest/status")
    public ResponseEntity<?> status(
            @RequestHeader(value = "X-Ingest-Key", required = false) String apiKey) {
        ResponseEntity<?> authError = checkAuth(apiKey);
        if (authError != null) return authError;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("inProgress", ingestionService.isIngestionInProgress());
        body.put("lastResult", ingestionService.getLastResult().orElse(null));
        return ResponseEntity.ok(body);
    }

    /* ─── Helpers ───────────────────────────────────────────────────────── */

    private ResponseEntity<?> checkAuth(String apiKey) {
        if (ingestionApiKey == null || ingestionApiKey.isBlank()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "INGESTION_API_KEY is not configured on the server"));
        }
        if (apiKey == null || !constantTimeEquals(apiKey, ingestionApiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Missing or invalid X-Ingest-Key header"));
        }
        return null;
    }

    private boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }
}
