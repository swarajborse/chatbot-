package com.wce.smartbot.service;

import com.wce.smartbot.config.VectorStoreManager;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates the full ingestion pipeline:
 * scrape → clean → chunk → embed → store.
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    private final WebScraperService scraperService;
    private final EmbeddingModel embeddingModel;
    private final VectorStoreManager vectorStoreManager;
    private final AtomicBoolean ingestionInProgress = new AtomicBoolean(false);

    @Value("${app.ingestion.chunk-size:1500}")
    private int chunkSize;

    @Value("${app.ingestion.chunk-overlap:200}")
    private int chunkOverlap;

    /* ─── Result VO ────────────────────────────────────────────────────── */

    public record IngestionResult(
            int pagesScraped,
            int chunksCreated,
            int errors,
            List<String> errorDetails,
            long durationMs
    ) {}

    /* ─── Constructor ──────────────────────────────────────────────────── */

    public IngestionService(WebScraperService scraperService,
                            EmbeddingModel embeddingModel,
                            VectorStoreManager vectorStoreManager) {
        this.scraperService = scraperService;
        this.embeddingModel = embeddingModel;
        this.vectorStoreManager = vectorStoreManager;
    }

    /* ─── Public API ───────────────────────────────────────────────────── */

    public IngestionResult ingest(List<String> urls) {
        if (!ingestionInProgress.compareAndSet(false, true)) {
            throw new IllegalStateException("Ingestion is already in progress. Please wait.");
        }

        long start = System.currentTimeMillis();

        try {
            if (urls == null || urls.isEmpty()) {
                urls = scraperService.getDefaultUrls();
            }

            DocumentSplitter splitter = DocumentSplitters.recursive(chunkSize, chunkOverlap);
            InMemoryEmbeddingStore<TextSegment> newStore = new InMemoryEmbeddingStore<>();

            int pagesScraped = 0;
            int totalChunks = 0;
            int errors = 0;
            List<String> errorDetails = new ArrayList<>();

            for (String url : urls) {
                try {
                    WebScraperService.ScrapedPage page = scraperService.scrapePage(url);

                    if (page.content().length() < 50) {
                        log.warn("Skipping {} — too little content ({} chars)", url, page.content().length());
                        continue;
                    }

                    // Create LangChain4j Document with metadata
                    Metadata metadata = new Metadata();
                    metadata.put("url", page.url());
                    metadata.put("title", page.title());
                    Document document = Document.from(page.content(), metadata);

                    // Split → embed → store
                    List<TextSegment> segments = splitter.split(document);
                    for (TextSegment segment : segments) {
                        Embedding embedding = embeddingModel.embed(segment).content();
                        newStore.add(embedding, segment);
                        totalChunks++;
                    }

                    pagesScraped++;
                    log.info("✓ {} → {} chunks", page.title(), segments.size());

                    // Polite delay between requests
                    Thread.sleep(500);

                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Ingestion interrupted", ie);
                } catch (Exception e) {
                    errors++;
                    String msg = url + " — " + e.getMessage();
                    errorDetails.add(msg);
                    log.error("✗ Failed to ingest {}: {}", url, e.getMessage());
                }
            }

            // Atomically swap the store
            vectorStoreManager.replaceStore(newStore);
            long duration = System.currentTimeMillis() - start;

            log.info("Ingestion complete: {} pages, {} chunks, {} errors in {}ms",
                    pagesScraped, totalChunks, errors, duration);

            return new IngestionResult(pagesScraped, totalChunks, errors, errorDetails, duration);

        } finally {
            ingestionInProgress.set(false);
        }
    }

    public boolean isIngestionInProgress() {
        return ingestionInProgress.get();
    }
}
