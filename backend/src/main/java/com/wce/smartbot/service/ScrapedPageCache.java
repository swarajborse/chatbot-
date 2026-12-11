package com.wce.smartbot.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persistent TTL-based cache for scraped HTML pages and extracted PDF documents.
 *
 * <p>Stores extracted content, SHA-256 hash, HTTP caching headers ({@code ETag} and
 * {@code Last-Modified}), discovered links, and source dates so incremental crawls
 * skip unchanged resources and flush to disk atomically at the end of a run.</p>
 */
@Service
public class ScrapedPageCache {

    private static final Logger log = LoggerFactory.getLogger(ScrapedPageCache.class);

    private final Path cachePath;
    private final int ttlHours;
    private final ObjectMapper mapper;
    private final Map<String, CacheEntry> cache;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CachedPdfPage(int pageNumber, String content) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CacheEntry(
            String title,
            String content,
            String contentHash,
            Instant cachedAt,
            String etag,
            String lastModified,
            String sourceDate,
            String documentType,
            List<String> internalLinks,
            List<WebScraperService.DiscoveredPdf> pdfLinks,
            List<CachedPdfPage> pdfPages
    ) {
        public CacheEntry(String title, String content, String contentHash, Instant cachedAt) {
            this(title, content, contentHash, cachedAt, null, null, null, "HTML", null, null, null);
        }
    }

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

    /**
     * Normalizes a relative or non-canonical URL key into canonical {@code https://walchandsangli.ac.in...} form
     * so relative and absolute lookups always match the same cache entry.
     */
    public String canonicalKey(String url) {
        if (url == null || url.isBlank()) return url;
        String trimmed = url.trim();
        int hashIdx = trimmed.indexOf('#');
        if (hashIdx >= 0) trimmed = trimmed.substring(0, hashIdx);
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            if (!trimmed.startsWith("/")) trimmed = "/" + trimmed;
            trimmed = WebScraperService.BASE_URL + trimmed;
        }
        if (trimmed.startsWith("http://")) {
            trimmed = "https://" + trimmed.substring("http://".length());
        }
        trimmed = trimmed.replace("://www.walchandsangli.ac.in", "://walchandsangli.ac.in");
        return trimmed;
    }

    public Optional<WebScraperService.ScrapedPage> getFresh(String url) {
        return getFreshEntry(url)
                .map(entry -> new WebScraperService.ScrapedPage(canonicalKey(url), entry.title(), entry.content()));
    }

    public Optional<CacheEntry> getFreshEntry(String url) {
        String key = canonicalKey(url);
        CacheEntry entry = cache.get(key);
        if (entry == null) return Optional.empty();

        boolean fresh = entry.cachedAt() != null && entry.cachedAt()
                .plus(ttlHours, ChronoUnit.HOURS)
                .isAfter(Instant.now());

        if (!fresh) {
            log.debug("Cache stale (TTL={}h) for {}", ttlHours, key);
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    public Optional<CacheEntry> getEntry(String url) {
        return Optional.ofNullable(cache.get(canonicalKey(url)));
    }

    public boolean hasChanged(String url, String newHash) {
        CacheEntry entry = cache.get(canonicalKey(url));
        return entry == null || !Objects.equals(entry.contentHash(), newHash);
    }

    public void put(String url, WebScraperService.ScrapedPage page) {
        String key = canonicalKey(url);
        String hash = sha256(page.content());
        cache.put(key, new CacheEntry(
                page.title(), page.content(), hash, Instant.now(),
                null, null, null, "HTML", null, null, null));
        persistCache();
    }

    public void putDetailed(WebScraperService.DetailedScrapedPage page, boolean persistImmediately) {
        String key = canonicalKey(page.url());
        String hash = sha256(page.content());
        cache.put(key, new CacheEntry(
                page.title(),
                page.content(),
                hash,
                Instant.now(),
                page.etag(),
                page.lastModified(),
                page.sourceDate(),
                "HTML",
                page.internalLinks(),
                page.pdfLinks(),
                null
        ));
        if (persistImmediately) {
            persistCache();
        }
    }

    public void putPdf(PdfScraperService.PdfDocumentResult pdf, boolean persistImmediately) {
        String key = canonicalKey(pdf.pdfUrl());
        String combined = pdf.combinedContent();
        String hash = sha256(combined);
        List<CachedPdfPage> cachedPages = pdf.pages().stream()
                .map(p -> new CachedPdfPage(p.pageNumber(), p.content()))
                .toList();
        cache.put(key, new CacheEntry(
                pdf.title(),
                combined,
                hash,
                Instant.now(),
                pdf.etag(),
                pdf.lastModified(),
                pdf.sourceDate(),
                "PDF",
                null,
                null,
                cachedPages
        ));
        if (persistImmediately) {
            persistCache();
        }
    }

    /** Refreshes the {@code cachedAt} timestamp when a server returns 304 Not Modified. */
    public void touch(String url) {
        String key = canonicalKey(url);
        cache.computeIfPresent(key, (k, e) -> new CacheEntry(
                e.title(), e.content(), e.contentHash(), Instant.now(),
                e.etag(), e.lastModified(), e.sourceDate(), e.documentType(),
                e.internalLinks(), e.pdfLinks(), e.pdfPages()));
    }

    public synchronized void flush() {
        persistCache();
    }

    public String sha256(String text) {
        if (text == null) return "";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }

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
            Map<String, CacheEntry> normalized = new ConcurrentHashMap<>();
            loaded.forEach((k, v) -> normalized.put(canonicalKey(k), v));
            log.info("Loaded page cache: {} entries from {}", normalized.size(), cachePath.toAbsolutePath());
            return normalized;
        } catch (IOException e) {
            log.warn("Failed to load page cache ({}), starting fresh", e.getMessage());
            return new ConcurrentHashMap<>();
        }
    }

    private synchronized void persistCache() {
        try {
            Path parent = cachePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = cachePath.resolveSibling(cachePath.getFileName() + ".tmp");
            mapper.writeValue(tmp.toFile(), cache);
            Files.move(tmp, cachePath, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Failed to persist page cache: {}", e.getMessage());
        }
    }
}
