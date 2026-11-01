package com.wce.smartbot.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TTL-based page-content cache for the ingestion pipeline.
 *
 * <p>Stores each scraped page's text content alongside its SHA-256 hash and the
 * timestamp of when it was last fetched. During an incremental ingest, a page
 * whose cache entry is still within the TTL window is returned directly —
 * avoiding a network round-trip entirely. Once the TTL expires the page is
 * re-scraped; only pages whose content hash changes are re-chunked and
 * re-embedded.
 *
 * <p>The cache is persisted to disk as a JSON file (default:
 * {@code ./data/page-cache.json}) so it survives application restarts.
 */
@Service
public class ScrapedPageCache {

    private static final Logger log = LoggerFactory.getLogger(ScrapedPageCache.class);

    private final Path cachePath;
    private final int ttlHours;
    private final ObjectMapper mapper;
    private final Map<String, CacheEntry> cache;

    /* ─── Value object ──────────────────────────────────────────────────── */

    /**
     * @param title      Page title at the time it was scraped.
     * @param content    Extracted plain-text content.
     * @param contentHash SHA-256 of {@code content} (used for change detection).
     * @param cachedAt   When this entry was written.
     */
    public record CacheEntry(
            String title,
            String content,
            String contentHash,
            Instant cachedAt
    ) {}

    /* ─── Constructor ───────────────────────────────────────────────────── */

    public ScrapedPageCache(
            @Value("${app.ingestion.cache-path:./data/page-cache.json}") String cachePath,
            @Value("${app.ingestion.cache-ttl-hours:24}") int ttlHours) {
        this.cachePath = Path.of(cachePath);
        this.ttlHours  = ttlHours;
        this.mapper    = new ObjectMapper()
                .findAndRegisterModules()
                .enable(SerializationFeature.INDENT_OUTPUT);
        this.cache     = loadCache();
    }

    /* ─── Public API ────────────────────────────────────────────────────── */

    /**
     * Returns a cached {@link WebScraperService.ScrapedPage} if the entry is
     * still within the TTL window; otherwise returns empty.
     */
    public Optional<WebScraperService.ScrapedPage> getFresh(String url) {
        CacheEntry entry = cache.get(url);
        if (entry == null) return Optional.empty();

        boolean fresh = entry.cachedAt()
                .plus(ttlHours, ChronoUnit.HOURS)
                .isAfter(Instant.now());

        if (!fresh) {
            log.debug("Cache stale (TTL={}h) for {}", ttlHours, url);
            return Optional.empty();
        }
        return Optional.of(new WebScraperService.ScrapedPage(url, entry.title(), entry.content()));
    }

    /**
     * Returns {@code true} when the supplied content hash differs from what is
     * stored in the cache for this URL — i.e., the page content has changed.
     * Also returns {@code true} when there is no cache entry.
     */
    public boolean hasChanged(String url, String newHash) {
        CacheEntry entry = cache.get(url);
        return entry == null || !entry.contentHash().equals(newHash);
    }

    /**
     * Writes a scraped page into the cache and persists the whole cache to disk.
     *
     * @param url  Absolute URL of the page.
     * @param page The freshly scraped page.
     */
    public void put(String url, WebScraperService.ScrapedPage page) {
        String hash = sha256(page.content());
        cache.put(url, new CacheEntry(page.title(), page.content(), hash, Instant.now()));
        persistCache();
    }

    /**
     * Computes the SHA-256 hex digest of the given text.
     * Used externally by {@link IngestionService} for change detection.
     */
    public String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }

    /** Number of entries currently in the in-memory cache. */
    public int size() {
        return cache.size();
    }

    /* ─── Internals ─────────────────────────────────────────────────────── */

    private Map<String, CacheEntry> loadCache() {
        if (!Files.exists(cachePath)) {
            log.info("No page cache found at {} — starting fresh", cachePath.toAbsolutePath());
            return new ConcurrentHashMap<>();
        }
        try {
            Map<String, CacheEntry> loaded = mapper.readValue(
                    cachePath.toFile(),
                    new TypeReference<Map<String, CacheEntry>>() {});
            log.info("Loaded page cache: {} entries from {}", loaded.size(), cachePath.toAbsolutePath());
            return new ConcurrentHashMap<>(loaded);
        } catch (IOException e) {
            log.warn("Failed to load page cache ({}), starting fresh", e.getMessage());
            return new ConcurrentHashMap<>();
        }
    }

    private void persistCache() {
        try {
            Files.createDirectories(cachePath.getParent());
            mapper.writeValue(cachePath.toFile(), cache);
        } catch (IOException e) {
            log.warn("Failed to persist page cache: {}", e.getMessage());
        }
    }
}

