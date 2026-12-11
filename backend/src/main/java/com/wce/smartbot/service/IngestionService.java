package com.wce.smartbot.service;

import com.wce.smartbot.config.VectorStoreManager;
import com.wce.smartbot.service.chunking.SmartDocumentSplitter;
import com.wce.smartbot.service.metadata.MetadataEnricher;
import com.wce.smartbot.service.versioning.DocumentVersionManager;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates the WCE website ingestion pipeline:
 * crawl/scrape (HTML + PDFs) → deduplicate → enrich metadata →
 * structure-aware chunking → embed (reusing unchanged vectors) → atomic store swap.
 *
 * <p>Uses ONLY official information crawled/scraped from {@code https://walchandsangli.ac.in/}.</p>
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);
    private static final String CHUNK_SCHEMA_VERSION = "v3";
    private static final int MIN_MEANINGFUL_CONTENT_CHARS = 60;

    private final WebScraperService scraperService;
    private final PdfScraperService pdfScraperService;
    private final ScrapedPageCache pageCache;
    private final EmbeddingModel embeddingModel;
    private final VectorStoreManager vectorStoreManager;
    private final MetadataEnricher metadataEnricher;
    private final DocumentVersionManager versionManager;
    private final AtomicBoolean ingestionInProgress = new AtomicBoolean(false);
    private volatile IngestionResult lastResult;

    @Value("${app.ingestion.chunk-size:800}")
    private int chunkSize = 800;

    @Value("${app.ingestion.chunk-overlap:100}")
    private int chunkOverlap = 100;

    @Value("${app.ingestion.pdf-enabled:true}")
    private boolean pdfEnabled = true;

    @Value("${app.ingestion.crawl-max-pages:500}")
    private int defaultMaxPages = 500;

    @Value("${app.ingestion.crawl-max-depth:5}")
    private int defaultMaxDepth = 5;

    /* ─── Result VO ────────────────────────────────────────────────────── */

    public record IngestionResult(
            int pagesScraped,
            int pagesCachedHit,
            int pdfsProcessed,
            int chunksCreated,
            int chunksReused,
            int duplicatesSkipped,
            int errors,
            List<String> errorDetails,
            long durationMs,
            Instant completedAt
    ) {
        // Convenience 7-arg constructor preserving backwards compatibility in tests/callers
        public IngestionResult(int pagesScraped, int pagesCachedHit, int pdfsProcessed,
                               int chunksCreated, int errors, List<String> errorDetails, long durationMs) {
            this(pagesScraped, pagesCachedHit, pdfsProcessed, chunksCreated, 0, 0, errors, errorDetails, durationMs, Instant.now());
        }
    }

    /* ─── Constructor ──────────────────────────────────────────────────── */

    public IngestionService(WebScraperService scraperService,
                            PdfScraperService pdfScraperService,
                            ScrapedPageCache pageCache,
                            EmbeddingModel embeddingModel,
                            VectorStoreManager vectorStoreManager,
                            MetadataEnricher metadataEnricher,
                            DocumentVersionManager versionManager) {
        this.scraperService     = scraperService;
        this.pdfScraperService  = pdfScraperService;
        this.pageCache          = pageCache;
        this.embeddingModel     = embeddingModel;
        this.vectorStoreManager = vectorStoreManager;
        this.metadataEnricher   = metadataEnricher;
        this.versionManager     = versionManager;
    }

    /* ─── Public API ───────────────────────────────────────────────────── */

    public IngestionResult ingest(List<String> urls) {
        return ingest(urls, false);
    }

    /**
     * Ingests a specific list of WCE URLs (or {@link WebScraperService#getDefaultUrls()}
     * when {@code urls} is null/empty) along with PDFs discovered on those pages.
     */
    public IngestionResult ingest(List<String> urls, boolean incremental) {
        if (!ingestionInProgress.compareAndSet(false, true)) {
            throw new IllegalStateException("Ingestion is already in progress. Please wait.");
        }

        long start = System.currentTimeMillis();
        try {
            List<String> targetUrls = (urls == null || urls.isEmpty())
                    ? scraperService.getDefaultUrls()
                    : urls;

            List<WebScraperService.DetailedScrapedPage> pages = new ArrayList<>();
            Map<String, WebScraperService.DiscoveredPdf> discoveredPdfs = new LinkedHashMap<>();
            List<String> errorDetails = new ArrayList<>();
            int pagesScraped = 0;
            int cacheHits = 0;
            int errors = 0;

            for (String rawUrl : targetUrls) {
                String normalized = scraperService.normalizeUrl(rawUrl);
                if (normalized == null) {
                    errors++;
                    errorDetails.add(rawUrl + " — Invalid or outside official WCE domain");
                    continue;
                }
                try {
                    ResolvedPageOutcome outcome = resolveHtmlPage(normalized, incremental);
                    if (outcome.fromCache()) cacheHits++; else pagesScraped++;
                    if (outcome.page() != null) {
                        pages.add(outcome.page());
                        for (WebScraperService.DiscoveredPdf pdf : outcome.page().pdfLinks()) {
                            discoveredPdfs.putIfAbsent(pdf.pdfUrl(), pdf);
                        }
                    }
                    if (!outcome.fromCache()) {
                        Thread.sleep(250);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Ingestion interrupted", ie);
                } catch (Exception e) {
                    errors++;
                    errorDetails.add(normalized + " — " + e.getMessage());
                    log.error("✗ Failed to scrape {}: {}", normalized, e.getMessage());
                }
            }

            IngestionResult result = processScrapedCorpus(
                    pages,
                    new ArrayList<>(discoveredPdfs.values()),
                    pagesScraped,
                    cacheHits,
                    errors,
                    errorDetails,
                    incremental,
                    start
            );
            this.lastResult = result;
            return result;
        } finally {
            pageCache.flush();
            versionManager.flush();
            ingestionInProgress.set(false);
        }
    }

    /**
     * Performs complete discovery (robots + XML sitemaps + seed BFS) and ingests all
     * discovered WCE HTML pages and PDF documents in a single pass.
     */
    public IngestionResult crawlAndIngest(String seed, Integer maxPages, Integer maxDepth, boolean incremental) {
        if (!ingestionInProgress.compareAndSet(false, true)) {
            throw new IllegalStateException("Ingestion is already in progress. Please wait.");
        }

        long start = System.currentTimeMillis();
        try {
            int capPages = maxPages != null ? Math.max(1, maxPages) : defaultMaxPages;
            int capDepth = maxDepth != null ? Math.max(1, maxDepth) : defaultMaxDepth;

            WebScraperService.CrawlOutcome crawl = scraperService.crawlAndScrape(
                    seed != null ? seed : "/", capPages, capDepth, pageCache, incremental);

            List<String> errorDetails = new ArrayList<>(crawl.errorDetails());
            IngestionResult result = processScrapedCorpus(
                    crawl.pages(),
                    crawl.discoveredPdfs(),
                    crawl.networkScrapes(),
                    crawl.cacheHits(),
                    crawl.errors(),
                    errorDetails,
                    incremental,
                    start
            );
            this.lastResult = result;
            return result;
        } finally {
            pageCache.flush();
            versionManager.flush();
            ingestionInProgress.set(false);
        }
    }

    public boolean isIngestionInProgress() {
        return ingestionInProgress.get();
    }

    public Optional<IngestionResult> getLastResult() {
        return Optional.ofNullable(lastResult);
    }

    /* ─── Core Corpus Indexing Pipeline ────────────────────────────────── */

    private IngestionResult processScrapedCorpus(
            List<WebScraperService.DetailedScrapedPage> pages,
            List<WebScraperService.DiscoveredPdf> discoveredPdfs,
            int pagesScraped,
            int cacheHits,
            int initialErrors,
            List<String> errorDetails,
            boolean incremental,
            long startMs) {

        DocumentSplitter splitter = new SmartDocumentSplitter(chunkSize, chunkSize + 200, chunkOverlap);
        InMemoryEmbeddingStore<TextSegment> newStore = new InMemoryEmbeddingStore<>();
        String chunkConfigTag = CHUNK_SCHEMA_VERSION + ":" + chunkSize + ":" + chunkOverlap;

        Set<String> seenContentHashes = new HashSet<>();
        int totalChunks = 0;
        int chunksReused = 0;
        int duplicatesSkipped = 0;
        int pdfsProcessed = 0;
        int errors = initialErrors;

        // ── Phase 1: HTML pages ─────────────────────────────────────────
        for (WebScraperService.DetailedScrapedPage page : pages) {
            if (!hasMeaningfulContent(page.content())) {
                log.debug("Skipping low-content/stub page {} ({} chars)", page.url(),
                        page.content() != null ? page.content().length() : 0);
                continue;
            }

            String contentHash = metadataEnricher.computeContentHash(page.content());
            if (!seenContentHashes.add(contentHash)) {
                duplicatesSkipped++;
                log.debug("Skipping duplicate HTML content at {}", page.url());
                continue;
            }

            String academicYear = metadataEnricher.inferAcademicYear(page.title(), page.content(), page.url());
            String sourceDate = metadataEnricher.inferPublicationDate(
                    page.title(), page.content(), page.url(), page.sourceDate());

            DocumentVersionManager.IngestCheckResult check =
                    versionManager.processDocument(page.url(), page.title(), page.content(), academicYear, false);

            if (tryReuseEmbeddings(newStore, page.url(), check, chunkConfigTag, sourceDate)) {
                int reused = vectorStoreManager.getExistingMatchesForUrl(page.url()).size();
                chunksReused += reused;
                totalChunks += reused;
                continue;
            }

            Metadata metadata = buildHtmlMetadata(page, check.record(), sourceDate, chunkConfigTag);
            Document document = Document.from(page.content(), metadata);
            List<TextSegment> segments = splitter.split(document);
            for (TextSegment segment : segments) {
                Embedding embedding = embeddingModel.embed(segment).content();
                newStore.add(embedding, segment);
                totalChunks++;
            }
        }

        // ── Phase 2: Discovered PDFs ────────────────────────────────────
        if (pdfEnabled && discoveredPdfs != null && !discoveredPdfs.isEmpty()) {
            try {
                List<String> pdfErrors = new ArrayList<>();
                List<PdfScraperService.PdfDocumentResult> pdfDocs = pdfScraperService.extractDiscoveredPdfs(
                        discoveredPdfs, pageCache, incremental, pdfErrors);
                errors += pdfErrors.size();
                errorDetails.addAll(pdfErrors);

                for (PdfScraperService.PdfDocumentResult pdfDoc : pdfDocs) {
                    String combined = pdfDoc.combinedContent();
                    if (combined.length() < MIN_MEANINGFUL_CONTENT_CHARS) continue;

                    String pdfHash = metadataEnricher.computeContentHash(combined);
                    if (!seenContentHashes.add(pdfHash)) {
                        duplicatesSkipped++;
                        log.debug("Skipping duplicate PDF content at {}", pdfDoc.pdfUrl());
                        continue;
                    }

                    String academicYear = metadataEnricher.inferAcademicYear(pdfDoc.title(), combined, pdfDoc.pdfUrl());
                    String sourceDate = metadataEnricher.inferPublicationDate(
                            pdfDoc.title(), combined, pdfDoc.pdfUrl(), pdfDoc.sourceDate());

                    DocumentVersionManager.IngestCheckResult check =
                            versionManager.processDocument(pdfDoc.pdfUrl(), pdfDoc.title(), combined, academicYear, false);

                    if (tryReuseEmbeddings(newStore, pdfDoc.pdfUrl(), check, chunkConfigTag, sourceDate)) {
                        int reused = vectorStoreManager.getExistingMatchesForUrl(pdfDoc.pdfUrl()).size();
                        chunksReused += reused;
                        totalChunks += reused;
                        pdfsProcessed++;
                        continue;
                    }

                    for (PdfScraperService.PdfPage pdfPage : pdfDoc.pages()) {
                        if (pdfPage.content().length() < 30) continue;
                        Metadata metadata = buildPdfMetadata(pdfDoc, pdfPage, check.record(), sourceDate, chunkConfigTag);
                        Document document = Document.from(pdfPage.content(), metadata);
                        List<TextSegment> segments = splitter.split(document);
                        for (TextSegment segment : segments) {
                            Embedding embedding = embeddingModel.embed(segment).content();
                            newStore.add(embedding, segment);
                            totalChunks++;
                        }
                    }
                    pdfsProcessed++;
                }
            } catch (Exception e) {
                errors++;
                errorDetails.add("PDF phase — " + e.getMessage());
                log.error("✗ PDF ingestion phase failed: {}", e.getMessage());
            }
        }

        // ── Atomic swap ─────────────────────────────────────────────────
        vectorStoreManager.replaceStore(newStore);
        long duration = System.currentTimeMillis() - startMs;

        log.info("Ingestion complete: {} scraped, {} cache hits, {} PDFs, {} total chunks ({} reused), {} dupes skipped, {} errors in {}ms",
                pagesScraped, cacheHits, pdfsProcessed, totalChunks, chunksReused, duplicatesSkipped, errors, duration);

        return new IngestionResult(pagesScraped, cacheHits, pdfsProcessed, totalChunks,
                chunksReused, duplicatesSkipped, errors, errorDetails, duration, Instant.now());
    }

    private boolean tryReuseEmbeddings(
            InMemoryEmbeddingStore<TextSegment> targetStore,
            String url,
            DocumentVersionManager.IngestCheckResult check,
            String chunkConfigTag,
            String sourceDate) {

        if (check.action() != DocumentVersionManager.IngestAction.DUPLICATE_UNCHANGED) {
            return false;
        }
        List<EmbeddingMatch<TextSegment>> existing = vectorStoreManager.getExistingMatchesForUrl(url);
        if (existing.isEmpty()) {
            return false;
        }
        Metadata firstMeta = existing.get(0).embedded().metadata();
        if (!Objects.equals(chunkConfigTag, firstMeta.getString("chunkVersion"))) {
            return false;
        }
        if (!Objects.equals(sourceDate, firstMeta.getString("publicationDate"))) {
            return false;
        }
        for (EmbeddingMatch<TextSegment> match : existing) {
            targetStore.add(match.embedding(), match.embedded());
        }
        return true;
    }

    private record ResolvedPageOutcome(WebScraperService.DetailedScrapedPage page, boolean fromCache) {}

    private ResolvedPageOutcome resolveHtmlPage(String normalizedUrl, boolean incremental) throws Exception {
        if (incremental) {
            Optional<ScrapedPageCache.CacheEntry> fresh = pageCache.getFreshEntry(normalizedUrl);
            if (fresh.isPresent()) {
                ScrapedPageCache.CacheEntry ce = fresh.get();
                WebScraperService.DetailedScrapedPage cached = new WebScraperService.DetailedScrapedPage(
                        normalizedUrl,
                        ce.title(),
                        ce.content(),
                        ce.lastModified(),
                        ce.etag(),
                        ce.sourceDate(),
                        ce.internalLinks() != null ? ce.internalLinks() : List.of(),
                        ce.pdfLinks() != null ? ce.pdfLinks() : List.of()
                );
                log.info("↩ [CACHE ] {}", cached.title());
                return new ResolvedPageOutcome(cached, true);
            }
        }

        Optional<ScrapedPageCache.CacheEntry> stale = incremental ? pageCache.getEntry(normalizedUrl) : Optional.empty();
        String prevEtag = stale.map(ScrapedPageCache.CacheEntry::etag).orElse(null);
        String prevLastMod = stale.map(ScrapedPageCache.CacheEntry::lastModified).orElse(null);

        WebScraperService.DetailedScrapedPage scraped = scraperService.scrapePageDetailed(normalizedUrl, prevEtag, prevLastMod);
        if (scraped == null && stale.isPresent()) {
            ScrapedPageCache.CacheEntry ce = stale.get();
            pageCache.touch(normalizedUrl);
            WebScraperService.DetailedScrapedPage reused = new WebScraperService.DetailedScrapedPage(
                    normalizedUrl, ce.title(), ce.content(), ce.lastModified(), ce.etag(), ce.sourceDate(),
                    ce.internalLinks() != null ? ce.internalLinks() : List.of(),
                    ce.pdfLinks() != null ? ce.pdfLinks() : List.of()
            );
            log.info("↩ [304   ] {}", reused.title());
            return new ResolvedPageOutcome(reused, true);
        }

        if (scraped != null) {
            pageCache.putDetailed(scraped, false);
            log.info("✓ [SCRAPE] {}", scraped.title());
        }
        return new ResolvedPageOutcome(scraped, false);
    }

    private boolean hasMeaningfulContent(String content) {
        if (content == null || content.isBlank()) return false;
        String withoutHeadingMarks = content.replaceAll("(?m)^#{1,6}\\s+.*$", "").trim();
        return withoutHeadingMarks.length() >= MIN_MEANINGFUL_CONTENT_CHARS || content.length() >= 100;
    }

    /* ─── Metadata builders ─────────────────────────────────────────────── */

    private Metadata buildHtmlMetadata(
            WebScraperService.DetailedScrapedPage page,
            DocumentVersionManager.DocumentRecord record,
            String sourceDate,
            String chunkConfigTag) {
        Metadata m = new Metadata();
        m.put("url",             page.url());
        m.put("title",           page.title());
        m.put("documentType",    "HTML");
        m.put("category",        metadataEnricher.inferCategory(page.url(), page.title()));
        m.put("department",      metadataEnricher.inferDepartment(page.url(), page.title()));
        m.put("academicYear",    record != null ? record.academicYear() : "General");
        m.put("publicationDate", sourceDate);
        m.put("crawledAt",       Instant.now().toString().substring(0, 10));
        m.put("version",         record != null ? String.valueOf(record.version()) : "1");
        m.put("status",          record != null ? record.status().name() : "ACTIVE");
        m.put("chunkVersion",    chunkConfigTag);
        return m;
    }

    private Metadata buildPdfMetadata(
            PdfScraperService.PdfDocumentResult pdfDoc,
            PdfScraperService.PdfPage page,
            DocumentVersionManager.DocumentRecord record,
            String sourceDate,
            String chunkConfigTag) {
        Metadata m = new Metadata();
        m.put("url",             page.pdfUrl());
        m.put("title",           pdfDoc.title());
        m.put("documentType",    "PDF");
        m.put("sourceFile",      page.sourceFile());
        m.put("pageNumber",      String.valueOf(page.pageNumber()));
        m.put("category",        metadataEnricher.inferCategory(page.pdfUrl(), pdfDoc.title()));
        m.put("department",      metadataEnricher.inferDepartment(page.pdfUrl(), pdfDoc.title()));
        m.put("academicYear",    record != null ? record.academicYear() : "General");
        m.put("publicationDate", sourceDate);
        m.put("crawledAt",       Instant.now().toString().substring(0, 10));
        m.put("version",         record != null ? String.valueOf(record.version()) : "1");
        m.put("status",          record != null ? record.status().name() : "ACTIVE");
        m.put("chunkVersion",    chunkConfigTag);
        return m;
    }
}
