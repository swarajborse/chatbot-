package com.wce.smartbot.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Downloads publicly accessible PDFs from the official WCE domain and extracts
 * clean page-by-page text and metadata using Apache PDFBox.
 *
 * <p>Improvements over naive {@code URL.openStream()}:</p>
 * <ul>
 *   <li>Uses {@link HttpClient} with explicit timeouts, {@code User-Agent}, redirect support,
 *       HTTP status verification, and conditional {@code ETag}/{@code Last-Modified} checks.</li>
 *   <li>Safely encodes unescaped spaces/characters common in WordPress PDF URLs.</li>
 *   <li>Verifies PDF content-type or {@code %PDF-} magic bytes to reject soft-404 HTML pages.</li>
 *   <li>Uses referring link anchor text and PDF document metadata for accurate source titles
 *       and source dates.</li>
 * </ul>
 */
@Service
public class PdfScraperService {

    static {
        WebScraperService.ensureSslInitialized();
    }

    private static final Logger log = LoggerFactory.getLogger(PdfScraperService.class);
    private static final String USER_AGENT = "WCE-SmartBot/2.0 (Educational Chatbot; +https://walchandsangli.ac.in/)";
    private static final int TIMEOUT_SECONDS = 30;
    private static final Set<String> GENERIC_TITLES = Set.of(
            "click here", "download", "view", "here", "link", "pdf", "open", "details", "read more", "untitled"
    );

    private static final Set<String> EXCLUDED_PDF_PATTERNS = Set.of(
            "webuploadform",
            "websiteupload",
            "blank-form",
            "blank_form"
    );

    private final long maxPdfBytes;
    private final int crawlDelayMs;
    private final HttpClient httpClient;

    public PdfScraperService() {
        this(25, 250);
    }

    @Autowired
    public PdfScraperService(
            @Value("${app.ingestion.pdf-max-size-mb:25}") int maxSizeMb,
            @Value("${app.ingestion.crawl-delay-ms:250}") int crawlDelayMs) {
        this.maxPdfBytes = Math.max(1L, maxSizeMb) * 1024L * 1024L;
        this.crawlDelayMs = Math.max(0, crawlDelayMs);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /* ─── Value objects ─────────────────────────────────────────────────── */

    public record PdfPage(
            String pdfUrl,
            String sourceFile,
            String title,
            int pageNumber,
            String content
    ) {}

    public record PdfDocumentResult(
            String pdfUrl,
            String sourceFile,
            String title,
            String sourceDate,
            String etag,
            String lastModified,
            List<PdfPage> pages,
            boolean fromCache
    ) {
        public String combinedContent() {
            StringBuilder sb = new StringBuilder();
            for (PdfPage p : pages) {
                if (sb.length() > 0) sb.append("\n\n");
                sb.append("[Page ").append(p.pageNumber()).append("]\n").append(p.content());
            }
            return sb.toString();
        }
    }

    /* ─── Public API ────────────────────────────────────────────────────── */

    /**
     * Downloads and extracts all permitted PDFs discovered on HTML pages,
     * reusing {@link ScrapedPageCache} when {@code incremental=true}.
     */
    public List<PdfDocumentResult> extractDiscoveredPdfs(
            List<WebScraperService.DiscoveredPdf> discovered,
            ScrapedPageCache cache,
            boolean incremental,
            List<String> errorDetails) {

        if (discovered == null || discovered.isEmpty()) {
            return List.of();
        }

        // Deduplicate by normalized PDF URL, keeping best anchor text
        Map<String, WebScraperService.DiscoveredPdf> unique = new LinkedHashMap<>();
        for (WebScraperService.DiscoveredPdf item : discovered) {
            if (item == null || !isPermittedPdf(item.pdfUrl())) continue;
            WebScraperService.DiscoveredPdf prev = unique.get(item.pdfUrl());
            if (prev == null || (isGenericTitle(prev.anchorText()) && !isGenericTitle(item.anchorText()))) {
                unique.put(item.pdfUrl(), item);
            }
        }

        log.info("Processing {} permitted PDF(s)...", unique.size());
        List<PdfDocumentResult> results = new ArrayList<>();

        for (WebScraperService.DiscoveredPdf item : unique.values()) {
            String pdfUrl = item.pdfUrl();
            String filename = extractFilename(pdfUrl);
            try {
                // 1. Fresh cache hit when incremental=true
                if (incremental && cache != null) {
                    Optional<ScrapedPageCache.CacheEntry> fresh = cache.getFreshEntry(pdfUrl);
                    if (fresh.isPresent() && fresh.get().pdfPages() != null && !fresh.get().pdfPages().isEmpty()) {
                        ScrapedPageCache.CacheEntry ce = fresh.get();
                        List<PdfPage> cachedPages = new ArrayList<>(ce.pdfPages().size());
                        for (ScrapedPageCache.CachedPdfPage cp : ce.pdfPages()) {
                            cachedPages.add(new PdfPage(pdfUrl, filename, ce.title(), cp.pageNumber(), cp.content()));
                        }
                        results.add(new PdfDocumentResult(
                                pdfUrl, filename, ce.title(), ce.sourceDate(),
                                ce.etag(), ce.lastModified(), cachedPages, true));
                        log.info("↩ [PDF CACHE] {} ({} page(s))", ce.title(), cachedPages.size());
                        continue;
                    }
                }

                // 2. Conditional GET headers from stale cache entry
                Optional<ScrapedPageCache.CacheEntry> stale = (incremental && cache != null)
                        ? cache.getEntry(pdfUrl) : Optional.empty();
                String prevEtag = stale.map(ScrapedPageCache.CacheEntry::etag).orElse(null);
                String prevLastMod = stale.map(ScrapedPageCache.CacheEntry::lastModified).orElse(null);

                PdfDocumentResult extracted = downloadAndExtract(
                        pdfUrl, item.anchorText(), item.referrerTitle(), prevEtag, prevLastMod);

                if (extracted == null && stale.isPresent() && stale.get().pdfPages() != null) {
                    // 304 Not Modified
                    ScrapedPageCache.CacheEntry ce = stale.get();
                    List<PdfPage> cachedPages = ce.pdfPages().stream()
                            .map(cp -> new PdfPage(pdfUrl, filename, ce.title(), cp.pageNumber(), cp.content()))
                            .toList();
                    results.add(new PdfDocumentResult(
                            pdfUrl, filename, ce.title(), ce.sourceDate(),
                            ce.etag(), ce.lastModified(), cachedPages, true));
                    cache.touch(pdfUrl);
                    log.info("↩ [PDF 304  ] {}", ce.title());
                    continue;
                }

                if (extracted != null && !extracted.pages().isEmpty()) {
                    results.add(extracted);
                    if (cache != null) {
                        cache.putPdf(extracted, false);
                    }
                    log.info("✓ [PDF      ] {} → {} page(s)", extracted.title(), extracted.pages().size());
                }

                if (crawlDelayMs > 0) Thread.sleep(crawlDelayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("✗ Skipping PDF {}: {}", pdfUrl, e.getMessage());
                if (errorDetails != null) {
                    errorDetails.add("PDF " + pdfUrl + " — " + e.getMessage());
                }
            }
        }

        return results;
    }

    /**
     * Discovers PDF links on the given HTML pages and extracts each permitted PDF.
     */
    public List<PdfPage> discoverAndExtract(List<String> htmlUrls) {
        Set<String> pdfUrls = discoverPdfLinks(htmlUrls);
        log.info("Discovered {} PDF link(s) from {} HTML page(s)", pdfUrls.size(), htmlUrls.size());

        List<PdfPage> results = new ArrayList<>();
        for (String pdfUrl : pdfUrls) {
            try {
                List<PdfPage> pages = extractFromUrl(pdfUrl);
                results.addAll(pages);
                log.info("✓ PDF {} → {} page(s)", pdfUrl, pages.size());
                if (crawlDelayMs > 0) Thread.sleep(crawlDelayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("✗ Skipping PDF {}: {}", pdfUrl, e.getMessage());
            }
        }
        return results;
    }

    /**
     * Downloads and extracts text page-by-page from a single PDF URL.
     */
    public List<PdfPage> extractFromUrl(String pdfUrl) throws IOException {
        PdfDocumentResult result = downloadAndExtract(pdfUrl, null, null, null, null);
        return result != null ? result.pages() : List.of();
    }

    /**
     * Extracts text pages from an already-loaded {@link PDDocument} (useful for unit tests).
     */
    public List<PdfPage> extractPages(PDDocument doc, String pdfUrl, String titleOverride) throws IOException {
        String filename = extractFilename(pdfUrl);
        String resolvedTitle = resolveTitle(titleOverride, null, doc.getDocumentInformation(), filename);
        int total = doc.getNumberOfPages();
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setSortByPosition(true);

        List<PdfPage> pages = new ArrayList<>();
        for (int p = 1; p <= total; p++) {
            stripper.setStartPage(p);
            stripper.setEndPage(p);
            String rawText = stripper.getText(doc);
            String cleaned = normalizePdfText(rawText);
            if (cleaned.length() < 30) continue;
            pages.add(new PdfPage(pdfUrl, filename, resolvedTitle, p, cleaned));
        }
        if (total > 0 && pages.isEmpty()) {
            log.warn("PDF {} has {} page(s) but yielded no extractable text (possibly scanned/image-only)",
                    pdfUrl, total);
        }
        return pages;
    }

    /* ─── Download & Parse Internals ────────────────────────────────────── */

    private PdfDocumentResult downloadAndExtract(
            String pdfUrl,
            String anchorText,
            String referrerTitle,
            String prevEtag,
            String prevLastMod) throws IOException {

        String safeUrl = encodeUri(pdfUrl);
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(safeUrl))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/pdf,application/octet-stream,*/*;q=0.8")
                .GET();

        if (prevEtag != null && !prevEtag.isBlank()) {
            reqBuilder.header("If-None-Match", prevEtag);
        }
        if (prevLastMod != null && !prevLastMod.isBlank()) {
            reqBuilder.header("If-Modified-Since", prevLastMod);
        }

        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while downloading PDF: " + pdfUrl, ie);
        }

        int status = response.statusCode();
        if (status == 304) {
            drainQuietly(response.body());
            return null;
        }
        if (status >= 400) {
            drainQuietly(response.body());
            throw new IOException("HTTP " + status + " for PDF " + pdfUrl);
        }

        // Reject oversized Content-Length before downloading
        OptionalLong contentLen = response.headers().firstValueAsLong("Content-Length");
        if (contentLen.isPresent() && contentLen.getAsLong() > maxPdfBytes) {
            drainQuietly(response.body());
            throw new IOException("PDF exceeds max allowed size (" + (contentLen.getAsLong() / (1024 * 1024)) + " MB)");
        }

        byte[] pdfBytes = readBounded(response.body(), maxPdfBytes);
        if (!looksLikePdf(pdfBytes, response.headers().firstValue("Content-Type").orElse(""))) {
            throw new IOException("Response does not appear to be a valid PDF document");
        }

        String filename = extractFilename(pdfUrl);
        String etag = response.headers().firstValue("ETag").orElse(null);
        String lastModified = response.headers().firstValue("Last-Modified").orElse(null);

        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            PDDocumentInformation info = doc.getDocumentInformation();
            String title = resolveTitle(anchorText, referrerTitle, info, filename);
            String sourceDate = extractPdfDate(info, lastModified);
            List<PdfPage> pages = extractPages(doc, pdfUrl, title);

            return new PdfDocumentResult(pdfUrl, filename, title, sourceDate, etag, lastModified, pages, false);
        }
    }

    private byte[] readBounded(InputStream in, long limit) throws IOException {
        try (in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            long total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > limit) {
                    throw new IOException("PDF stream exceeded max size limit of " + limit + " bytes");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private void drainQuietly(InputStream in) {
        if (in != null) {
            try { in.close(); } catch (IOException ignored) {}
        }
    }

    private boolean looksLikePdf(byte[] bytes, String contentType) {
        if (bytes == null || bytes.length < 5) return false;
        String header = new String(bytes, 0, Math.min(8, bytes.length), StandardCharsets.US_ASCII);
        if (header.startsWith("%PDF-")) return true;
        String ct = contentType.toLowerCase();
        return ct.contains("application/pdf") && bytes.length > 100;
    }

    private Set<String> discoverPdfLinks(List<String> htmlUrls) {
        Set<String> found = new LinkedHashSet<>();
        for (String htmlUrl : htmlUrls) {
            try {
                Document doc = Jsoup.connect(htmlUrl)
                        .userAgent(USER_AGENT)
                        .timeout(15_000)
                        .followRedirects(true)
                        .get();

                for (Element link : doc.select("a[href]")) {
                    String href = link.attr("abs:href").trim();
                    if (isPermittedPdf(href)) {
                        found.add(href);
                    }
                }
            } catch (Exception e) {
                log.warn("Could not scan {} for PDF links: {}", htmlUrl, e.getMessage());
            }
        }
        return found;
    }

    public boolean isPermittedPdf(String href) {
        if (href == null || href.isBlank()) return false;
        String lower = href.toLowerCase();
        if (!lower.contains("walchandsangli.ac.in")) return false;
        // Strip query string / fragment before checking .pdf extension
        String pathPart = lower;
        int q = pathPart.indexOf('?');
        if (q >= 0) pathPart = pathPart.substring(0, q);
        int f = pathPart.indexOf('#');
        if (f >= 0) pathPart = pathPart.substring(0, f);
        if (!pathPart.endsWith(".pdf")) return false;

        for (String excluded : EXCLUDED_PDF_PATTERNS) {
            if (lower.contains(excluded)) {
                log.debug("Skipping administrative/boilerplate PDF: {}", href);
                return false;
            }
        }
        return true;
    }

    private String encodeUri(String raw) {
        int q = raw.indexOf('?');
        String base = q >= 0 ? raw.substring(0, q) : raw;
        String query = q >= 0 ? raw.substring(q) : "";
        String encodedBase = base
                .replace(" ", "%20")
                .replace("[", "%5B")
                .replace("]", "%5D");
        return encodedBase + query;
    }

    private String resolveTitle(String anchorText, String referrerTitle, PDDocumentInformation info, String filename) {
        if (!isGenericTitle(anchorText)) {
            return cleanTitleString(anchorText);
        }
        if (info != null && !isGenericTitle(info.getTitle())) {
            String metaTitle = cleanTitleString(info.getTitle());
            if (!metaTitle.isBlank()) {
                return metaTitle;
            }
        }
        String fileTitle = filenameToTitle(filename);
        if (referrerTitle != null && !referrerTitle.isBlank()
                && !fileTitle.toLowerCase().contains(referrerTitle.toLowerCase())) {
            return referrerTitle + " — " + fileTitle;
        }
        return fileTitle;
    }

    private boolean isGenericTitle(String t) {
        if (t == null || t.isBlank()) return true;
        String lower = t.trim().toLowerCase();
        if (lower.length() < 4 || GENERIC_TITLES.contains(lower)) return true;
        return lower.startsWith("microsoft word -") && lower.length() < 22;
    }

    private String cleanTitleString(String s) {
        return s.replaceAll("(?i)^microsoft word\\s*-\\s*", "")
                .replaceAll("(?i)\\.docx?$", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String extractPdfDate(PDDocumentInformation info, String httpLastMod) {
        if (info != null) {
            Calendar mod = info.getModificationDate();
            if (mod == null) mod = info.getCreationDate();
            if (mod != null) {
                return DateTimeFormatter.ISO_LOCAL_DATE
                        .withZone(ZoneOffset.UTC)
                        .format(Instant.ofEpochMilli(mod.getTimeInMillis()));
            }
        }
        return httpLastMod;
    }

    private String extractFilename(String url) {
        String clean = url;
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int slash = clean.lastIndexOf('/');
        return (slash >= 0 && slash < clean.length() - 1) ? clean.substring(slash + 1) : clean;
    }

    private String filenameToTitle(String filename) {
        String base = filename.replaceAll("(?i)\\.pdf$", "");
        return base.replace("%20", " ").replace('-', ' ').replace('_', ' ')
                .replaceAll("\\s+", " ").trim();
    }

    private String normalizePdfText(String raw) {
        if (raw == null) return "";
        return raw
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                // Join hyphenated words broken across lines
                .replaceAll("([a-zA-Z])-\\n([a-zA-Z])", "$1$2")
                .replaceAll("\\n{3,}", "\n\n")
                .replaceAll("[ \\t]{2,}", " ")
                .trim();
    }
}
