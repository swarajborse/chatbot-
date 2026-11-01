package com.wce.smartbot.controller;

import com.wce.smartbot.service.IngestionService;
import com.wce.smartbot.service.IngestionService.IngestionResult;
import com.wce.smartbot.service.WebScraperService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Ingestion endpoints — all protected by the {@code X-Ingest-Key} header.
 *
 * <ul>
 *   <li>{@code POST /api/ingest} — ingest a fixed list of URLs (default 42 pages).</li>
 *   <li>{@code POST /api/ingest/crawl} — BFS-crawl from a seed URL then ingest.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api")
public class IngestController {

    private static final Logger log = LoggerFactory.getLogger(IngestController.class);

    private final IngestionService ingestionService;
    private final WebScraperService webScraperService;

    @Value("${app.ingestion.api-key:changeme}")
    private String ingestionApiKey;

    @Value("${app.ingestion.crawl-max-pages:200}")
    private int defaultMaxPages;

    public IngestController(IngestionService ingestionService,
                            WebScraperService webScraperService) {
        this.ingestionService  = ingestionService;
        this.webScraperService = webScraperService;
    }

    /* ─── Request bodies ────────────────────────────────────────────────── */

    /**
     * @param urls        List of URLs to ingest; omit to use the default 42-page list.
     * @param incremental When {@code true}, pages cached within the TTL window are
     *                    served from disk — no network request is made for them.
     *                    Changed pages are re-scraped and re-embedded automatically.
     *                    Defaults to {@code false} (full re-scrape).
     */
    public record IngestRequest(List<String> urls, Boolean incremental) {}

    /**
     * @param seed        Relative or absolute URL to start crawling from.
     *                    Defaults to {@code "/"} when omitted.
     * @param maxPages    Maximum number of pages to crawl.
     *                    Server-side cap applied; defaults to {@code app.ingestion.crawl-max-pages}.
     * @param incremental Same TTL-cache semantics as in {@link IngestRequest}.
     */
    public record CrawlRequest(String seed, Integer maxPages, Boolean incremental) {}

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

        log.info("Ingestion triggered via API");

        try {
            List<String> urls = (request != null) ? request.urls() : null;
            boolean incremental = request != null && Boolean.TRUE.equals(request.incremental());
            IngestionResult result = ingestionService.ingest(urls, incremental);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Ingestion failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Ingestion failed: " + e.getMessage()));
        }
    }

    /* ─── POST /api/ingest/crawl ────────────────────────────────────────── */

    /**
     * BFS-crawls the WCE website starting from {@code seed} (default: {@code "/"}),
     * then runs the full ingestion pipeline (HTML + PDFs) on all discovered URLs.
     *
     * <p>Example request body:
     * <pre>{@code
     * { "seed": "/", "maxPages": 150 }
     * }</pre>
     */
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

        String seed     = (request != null && request.seed() != null) ? request.seed() : "/";
        int    maxPages = (request != null && request.maxPages() != null)
                ? Math.min(request.maxPages(), defaultMaxPages)
                : defaultMaxPages;
        boolean incremental = request != null && Boolean.TRUE.equals(request.incremental());

        log.info("Crawl-and-ingest triggered via API: seed={}, maxPages={}, incremental={}",
                seed, maxPages, incremental);

        try {
            List<String> urls = webScraperService.crawlFromSeed(seed, maxPages);
            log.info("Crawl discovered {} page(s); starting ingestion...", urls.size());
            IngestionResult result = ingestionService.ingest(urls, incremental);
            return ResponseEntity.ok(Map.of(
                    "crawledPages", urls.size(),
                    "ingestionResult", result
            ));
        } catch (Exception e) {
            log.error("Crawl-and-ingest failed", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Crawl-and-ingest failed: " + e.getMessage()));
        }
    }

    /* ─── Helpers ───────────────────────────────────────────────────────── */

    private ResponseEntity<?> checkAuth(String apiKey) {
        if (apiKey == null || !apiKey.equals(ingestionApiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Missing or invalid X-Ingest-Key header"));
        }
        return null;
    }
}
