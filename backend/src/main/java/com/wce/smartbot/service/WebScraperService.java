package com.wce.smartbot.service;

import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.Security;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Crawls and scrapes publicly accessible HTML pages from the official WCE website
 * ({@code https://walchandsangli.ac.in/}).
 *
 * <h3>Key capabilities</h3>
 * <ul>
 *   <li><b>Robots &amp; XML Sitemap Discovery</b>: Reads {@code robots.txt} and standard
 *       WordPress/RankMath XML sitemaps ({@code sitemap_index.xml}, {@code wp-sitemap.xml},
 *       {@code sitemap.xml}) to discover pages and {@code <lastmod>} timestamps.</li>
 *   <li><b>URL Canonicalization &amp; Scope Guard</b>: Normalizes {@code http}/{@code www},
 *       strips fragments and share/tracking parameters, enforces allowed hosts, and tracks
 *       both {@code visited} and {@code queued} URLs to avoid redundant fetches.</li>
 *   <li><b>Single-Pass DOM Extraction</b>: Walks the cleaned DOM tree recursively to avoid
 *       duplicate text from nested Elementor containers while preserving headings, lists,
 *       Markdown tables, external WCE portal links, and PDF references with anchor text.</li>
 * </ul>
 */
@Service
public class WebScraperService {

    static {
        ensureSslInitialized();
    }

    public static void ensureSslInitialized() {
        // walchandsangli.ac.in serves only its leaf certificate, so Java must fetch the
        // missing Sectigo intermediate via AIA. Allow exactly the CA issuer URL this site needs.
        Security.setProperty("com.sun.security.allowedAIALocations",
                "http://crt.sectigo.com/SectigoPublicServerAuthenticationCADVR36.crt");
        System.setProperty("com.sun.security.enableAIAcaIssuers", "true");
    }

    private static final Logger log = LoggerFactory.getLogger(WebScraperService.class);

    public static final String BASE_URL = "https://walchandsangli.ac.in";
    private static final String USER_AGENT = "WCE-SmartBot/2.0 (Educational Chatbot; +https://walchandsangli.ac.in/)";
    private static final int TIMEOUT_MS = 15_000;
    private static final int MAX_SITEMAP_FETCHES = 25;

    private final int crawlDelayMs;
    private final int defaultMaxPages;
    private final int defaultMaxDepth;
    private final Set<String> allowedHosts;

    public WebScraperService() {
        this(250, 500, 5, "walchandsangli.ac.in,www.walchandsangli.ac.in");
    }

    @Autowired
    public WebScraperService(
            @Value("${app.ingestion.crawl-delay-ms:250}") int crawlDelayMs,
            @Value("${app.ingestion.crawl-max-pages:500}") int defaultMaxPages,
            @Value("${app.ingestion.crawl-max-depth:5}") int defaultMaxDepth,
            @Value("${app.ingestion.allowed-hosts:walchandsangli.ac.in,www.walchandsangli.ac.in}") String allowedHostsCsv) {
        this.crawlDelayMs = Math.max(0, crawlDelayMs);
        this.defaultMaxPages = Math.max(1, defaultMaxPages);
        this.defaultMaxDepth = Math.max(1, defaultMaxDepth);
        Set<String> hosts = new LinkedHashSet<>();
        if (allowedHostsCsv != null) {
            for (String h : allowedHostsCsv.split(",")) {
                String trimmed = h.trim().toLowerCase();
                if (!trimmed.isEmpty()) hosts.add(trimmed);
            }
        }
        if (hosts.isEmpty()) {
            hosts.add("walchandsangli.ac.in");
            hosts.add("www.walchandsangli.ac.in");
        }
        this.allowedHosts = Collections.unmodifiableSet(hosts);
    }

    private static final Set<String> REMOVE_SELECTORS = Set.of(
            "script", "style", "noscript", "iframe", "svg",
            "nav", "footer", "header",
            ".elementor-location-footer",
            ".elementor-location-header",
            ".elementor-widget-n-menu",
            ".elementor-nav-menu",
            ".e-n-menu",
            "#cookie-notice",
            ".wp-block-comments",
            ".comment-respond",
            ".breadcrumb",
            ".rank-math-breadcrumb",
            ".elementor-share-buttons",
            ".elementor-widget-share-buttons",
            ".elementor-search-form",
            ".elementor-widget-search-form",
            ".elementor-social-icons-wrapper",
            ".elementor-widget-social-icons",
            ".skip-link",
            ".screen-reader-text",
            ".elementor-screen-only",
            ".wp-block-search",
            ".widget_search",
            "form.search-form"
    );

    private static final String[] CONTAINER_SELECTORS = {
            "main", ".site-content", "article", "#content", ".elementor"
    };

    private static final Set<String> TRACKING_QUERY_PARAMS = Set.of(
            "share", "nb", "replytocom", "print", "preview", "fbclid", "gclid", "mc_cid", "mc_eid"
    );

    private static final Set<String> SKIP_EXTENSIONS = Set.of(
            ".pdf", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico",
            ".css", ".js", ".zip", ".rar", ".tar", ".gz", ".7z", ".exe",
            ".mp4", ".mp3", ".avi", ".mov", ".woff", ".woff2", ".ttf", ".eot",
            ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx"
    );

    private static final Set<String> CRAWL_SKIP_PATTERNS = Set.of(
            "/wp-admin", "/wp-login", "/wp-json", "/wp-content", "/wp-includes",
            "/feed", "/xmlrpc", "/comments/feed", "/author/", "/tag/",
            "/cart", "/checkout", "/my-account",
            "mailto:", "tel:", "javascript:"
    );

    private static final Set<String> GENERIC_TITLES = Set.of(
            "overview", "faculty", "home", "wce page", "notices", "circulars", "about"
    );

    private static final Set<String> NOISE_LINES = Set.of(
            "share this page", "share this page,", "follow us", "skip to content",
            "search", "enquire now", "enquire now →", "enquire now ->"
    );

    private static final Pattern LOREM_IPSUM_PATTERN = Pattern.compile(
            "(?i)lorem ipsum dolor sit amet.*?(?:\\n|$)");

    // ── URL patterns → category ──────────────────────────────────────────
    private static final Map<String, String> CATEGORY_PATTERNS = Map.ofEntries(
            Map.entry("/admissions",            "Admissions"),
            Map.entry("/post-graduate",         "Admissions"),
            Map.entry("/department-of-",        "Department"),
            Map.entry("/student-careers",       "Placement"),
            Map.entry("/campus-life",           "Campus Life"),
            Map.entry("/research-development",  "Research"),
            Map.entry("/about",                 "About"),
            Map.entry("/anti-ragging",          "Policy"),
            Map.entry("/alumni",                "Alumni"),
            Map.entry("/master-of-business",    "Programme"),
            Map.entry("/bachelor-of-design",    "Programme"),
            Map.entry("/integrated-b-tech",     "Programme"),
            Map.entry("/communication",         "Contact"),
            Map.entry("/academics",             "Academics"),
            Map.entry("/exam",                  "Examination"),
            Map.entry("/examination",           "Examination"),
            Map.entry("/notice",                "Notices"),
            Map.entry("/circular",              "Circulars")
    );

    // ── URL patterns → department abbreviation ───────────────────────────
    private static final Map<String, String> DEPARTMENT_PATTERNS = Map.ofEntries(
            Map.entry("/department-of-computer-engineering",                       "CE"),
            Map.entry("/department-of-information-technology",                     "IT"),
            Map.entry("/department-of-electrical-engg",                            "Electrical"),
            Map.entry("/department-of-electronics-engg",                           "Electronics"),
            Map.entry("/department-of-mechanical-engineering",                     "Mechanical"),
            Map.entry("/department-of-civil-engineering",                          "Civil"),
            Map.entry("/department-of-artificial-intelligence-and-machine-learning", "AI&ML")
    );

    /* ─── Value Objects ────────────────────────────────────────────────── */

    public record ScrapedPage(String url, String title, String content) {}

    public record DiscoveredPdf(
            String pdfUrl,
            String anchorText,
            String referrerUrl,
            String referrerTitle
    ) {}

    public record DetailedScrapedPage(
            String url,
            String title,
            String content,
            String lastModified,
            String etag,
            String sourceDate,
            List<String> internalLinks,
            List<DiscoveredPdf> pdfLinks
    ) {
        public ScrapedPage toScrapedPage() {
            return new ScrapedPage(url, title, content);
        }
    }

    public record CrawlOutcome(
            List<DetailedScrapedPage> pages,
            List<DiscoveredPdf> discoveredPdfs,
            int cacheHits,
            int networkScrapes,
            int errors,
            List<String> errorDetails
    ) {}

    private record CrawlFrontierItem(String url, int depth) {}

    /* ─── Public Scraping API ──────────────────────────────────────────── */

    /**
     * Scrapes a single HTML page (preserving backwards compatibility with callers).
     */
    public ScrapedPage scrapePage(String url) throws IOException {
        return scrapePageDetailed(url, null, null).toScrapedPage();
    }

    /**
     * Scrapes a single HTML page with optional conditional HTTP headers and returns
     * extracted content alongside all discovered internal HTML and PDF links.
     *
     * @return {@code null} when server responds {@code 304 Not Modified}
     */
    public DetailedScrapedPage scrapePageDetailed(String url, String etag, String lastModified) throws IOException {
        String normalized = normalizeUrl(url);
        if (normalized == null) {
            throw new IOException("Invalid or disallowed URL: " + url);
        }
        log.info("Scraping: {}", normalized);

        Connection conn = Jsoup.connect(normalized)
                .userAgent(USER_AGENT)
                .timeout(TIMEOUT_MS)
                .followRedirects(true)
                .ignoreHttpErrors(true);

        if (etag != null && !etag.isBlank()) {
            conn.header("If-None-Match", etag);
        }
        if (lastModified != null && !lastModified.isBlank()) {
            conn.header("If-Modified-Since", lastModified);
        }

        Connection.Response response = conn.execute();
        int status = response.statusCode();
        if (status == 304) {
            log.debug("304 Not Modified: {}", normalized);
            return null;
        }
        if (status >= 400) {
            throw new IOException("HTTP " + status + " for " + normalized);
        }

        String contentType = response.contentType();
        if (contentType != null) {
            String ctLower = contentType.toLowerCase();
            if (!ctLower.contains("text/html") && !ctLower.contains("application/xhtml")) {
                throw new IOException("Skipping non-HTML content type (" + contentType + ") for " + normalized);
            }
        }

        Document doc = response.parse();
        String finalUrl = normalizeUrl(response.url().toString());
        if (finalUrl == null) finalUrl = normalized;

        String respEtag = response.header("ETag");
        String respLastMod = response.header("Last-Modified");

        return parseDocument(doc, finalUrl, respLastMod, respEtag);
    }

    /**
     * Parses a Jsoup {@link Document} in a single pass: collects internal links,
     * collects PDF links with anchor context, removes HTML noise, enriches generic
     * titles, and extracts clean structured text/tables without nested duplication.
     */
    public DetailedScrapedPage parseDocument(Document doc, String sourceUrl, String httpLastModified, String etag) {
        String canonicalFromTag = extractCanonicalUrl(doc, sourceUrl);
        String effectiveUrl = canonicalFromTag != null ? canonicalFromTag : sourceUrl;

        String sourceDate = extractSourceDate(doc, httpLastModified);

        // 1. Collect links from full DOM BEFORE removing nav/header/footer
        List<String> internalLinks = collectInternalHtmlLinks(doc);
        String rawTitle = cleanPageTitle(doc.title(), effectiveUrl);
        List<DiscoveredPdf> pdfLinks = collectPdfLinks(doc, effectiveUrl, rawTitle);

        // 2. Remove noisy elements
        for (String selector : REMOVE_SELECTORS) {
            doc.select(selector).remove();
        }

        // 3. Extract clean structured content
        String content = extractContent(doc);

        return new DetailedScrapedPage(
                effectiveUrl,
                rawTitle,
                content,
                httpLastModified,
                etag,
                sourceDate,
                internalLinks,
                pdfLinks
        );
    }

    /* ─── Crawling API ─────────────────────────────────────────────────── */

    /**
     * Returns the baseline seed WCE paths so critical sections are always visited
     * even if unlinked from the homepage or missing from sitemaps.
     */
    public List<String> getDefaultUrls() {
        return List.of(
                // Home & About
                "/",
                "/about/wce-at-glance/",
                "/about/vision-mission/",
                "/about/nirf-nba-and-naac/",
                "/about/director/",

                // Admissions
                "/admissions/",
                "/admissions/first-year-btech/",
                "/admissions/direct-second-year-b-tech/",
                "/admissions/fees-as-per-authorities-dte-fra/",
                "/admissions/institute-level-notifications/",
                "/admissions/phd/",
                "/post-graduate/m-tech/",

                // Departments (hub + overview + faculty pages)
                "/academics/departments/",
                "/department-of-computer-engineering/",
                "/department-of-computer-engineering/overview/",
                "/department-of-information-technology/",
                "/department-of-information-technology/overview-it/",
                "/department-of-electrical-engg/",
                "/department-of-electrical-engg/overview-electrical/",
                "/department-of-electronics-engg/",
                "/department-of-electronics-engg/overview-electronics/",
                "/department-of-mechanical-engineering/",
                "/department-of-mechanical-engineering/overview/",
                "/department-of-civil-engineering/",
                "/department-of-civil-engineering/overview-ce/",
                "/department-of-artificial-intelligence-and-machine-learning/",
                "/department-of-artificial-intelligence-and-machine-learning/overview-ai/",

                "/department-of-computer-engineering/faculty/",
                "/department-of-information-technology/faculty-it/",
                "/department-of-electrical-engg/faculty-electrical/",
                "/department-of-electronics-engg/faculty-electronics/",
                "/department-of-mechanical-engineering/faculty/",
                "/department-of-civil-engineering/faculty-ce/",
                "/department-of-artificial-intelligence-and-machine-learning/faculty-ai/",

                // Placements & careers
                "/student-careers/",
                "/student-careers/overview/",
                "/student-careers/career-development-cell/",
                "/student-careers/career-development-cell/placement-in-wce/",
                "/student-careers/career-development-cell/internships/",

                // Campus life
                "/campus-life/",
                "/campus-life/hostels-cl/",
                "/campus-life/sports-activities/",
                "/campus-life/student-clubs/",
                "/campus-life/student-scholarships/",
                "/campus-life/online-platforms/",
                "/campus-life/library/",

                // Programmes, contact, research, policy, alumni
                "/master-of-business-administration/",
                "/bachelor-of-design/",
                "/integrated-b-tech-m-tech-programme/",
                "/communication/",
                "/research-development/",
                "/anti-ragging/",
                "/alumni/"
        );
    }

    /**
     * BFS crawler that discovers internal HTML URLs starting from {@code seedPath}.
     */
    public List<String> crawlFromSeed(String seedPath, int maxPages) {
        int cap = maxPages > 0 ? maxPages : defaultMaxPages;
        String seedUrl = normalizeUrl(seedPath);
        if (seedUrl == null) seedUrl = BASE_URL + "/";

        RobotsInfo robots = fetchRobotsInfo();
        Map<String, String> sitemapUrls = discoverSitemapUrls(robots.sitemaps());

        Set<String> visited = new LinkedHashSet<>();
        Set<String> queued = new LinkedHashSet<>();
        Deque<CrawlFrontierItem> queue = new ArrayDeque<>();

        enqueueUrl(seedUrl, 0, robots.disallowedPaths(), visited, queued, queue);
        for (String defaultPath : getDefaultUrls()) {
            enqueueUrl(normalizeUrl(defaultPath), 1, robots.disallowedPaths(), visited, queued, queue);
        }
        for (String smUrl : sitemapUrls.keySet()) {
            enqueueUrl(smUrl, 1, robots.disallowedPaths(), visited, queued, queue);
        }

        while (!queue.isEmpty() && visited.size() < cap) {
            CrawlFrontierItem item = queue.poll();
            String current = item.url();
            if (visited.contains(current)) continue;

            try {
                DetailedScrapedPage page = scrapePageDetailed(current, null, null);
                visited.add(current);
                if (page != null && item.depth() < defaultMaxDepth) {
                    for (String next : page.internalLinks()) {
                        enqueueUrl(next, item.depth() + 1, robots.disallowedPaths(), visited, queued, queue);
                    }
                }
                if (crawlDelayMs > 0) Thread.sleep(crawlDelayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("Crawl skip {}: {}", current, e.getMessage());
            }
        }

        log.info("Crawl discovery complete: {} HTML pages discovered from {}", visited.size(), seedUrl);
        return new ArrayList<>(visited);
    }

    /**
     * Full single-pass crawl + scrape + link/PDF discovery with optional TTL cache reuse.
     * Avoids fetching pages twice during crawl + ingest.
     */
    public CrawlOutcome crawlAndScrape(
            String seedPath,
            int maxPages,
            int maxDepth,
            ScrapedPageCache pageCache,
            boolean incremental) {

        int cap = maxPages > 0 ? maxPages : defaultMaxPages;
        int depthCap = maxDepth > 0 ? maxDepth : defaultMaxDepth;
        String seedUrl = normalizeUrl(seedPath != null ? seedPath : "/");
        if (seedUrl == null) seedUrl = BASE_URL + "/";

        RobotsInfo robots = fetchRobotsInfo();
        Map<String, String> sitemapLastMods = discoverSitemapUrls(robots.sitemaps());
        log.info("Discovery seeds: {} sitemap URL(s), {} default URL(s), robots disallow={}",
                sitemapLastMods.size(), getDefaultUrls().size(), robots.disallowedPaths().size());

        Set<String> visited = new LinkedHashSet<>();
        Set<String> queued = new LinkedHashSet<>();
        Deque<CrawlFrontierItem> queue = new ArrayDeque<>();

        enqueueUrl(seedUrl, 0, robots.disallowedPaths(), visited, queued, queue);
        for (String def : getDefaultUrls()) {
            enqueueUrl(normalizeUrl(def), 1, robots.disallowedPaths(), visited, queued, queue);
        }
        for (String smUrl : sitemapLastMods.keySet()) {
            enqueueUrl(smUrl, 1, robots.disallowedPaths(), visited, queued, queue);
        }

        List<DetailedScrapedPage> pages = new ArrayList<>();
        Map<String, DiscoveredPdf> pdfMap = new LinkedHashMap<>();
        List<String> errorDetails = new ArrayList<>();
        int cacheHits = 0;
        int networkScrapes = 0;
        int errors = 0;

        while (!queue.isEmpty() && visited.size() < cap) {
            CrawlFrontierItem item = queue.poll();
            String url = item.url();
            if (visited.contains(url)) continue;

            try {
                // Check fresh cache entry when incremental=true
                if (incremental && pageCache != null) {
                    Optional<ScrapedPageCache.CacheEntry> freshEntry = pageCache.getFreshEntry(url);
                    if (freshEntry.isPresent()) {
                        ScrapedPageCache.CacheEntry ce = freshEntry.get();
                        // Only skip network if cached entry already recorded discovered links (or no children needed)
                        if (ce.internalLinks() != null) {
                            visited.add(url);
                            cacheHits++;
                            DetailedScrapedPage cachedPage = new DetailedScrapedPage(
                                    url, ce.title(), ce.content(), ce.lastModified(), ce.etag(),
                                    ce.sourceDate() != null ? ce.sourceDate() : sitemapLastMods.get(url),
                                    ce.internalLinks(),
                                    ce.pdfLinks() != null ? ce.pdfLinks() : List.of()
                            );
                            pages.add(cachedPage);
                            mergePdfs(pdfMap, cachedPage.pdfLinks());
                            if (item.depth() < depthCap) {
                                for (String next : cachedPage.internalLinks()) {
                                    enqueueUrl(next, item.depth() + 1, robots.disallowedPaths(), visited, queued, queue);
                                }
                            }
                            log.info("↩ [CACHE ] {} ({})", cachedPage.title(), url);
                            continue;
                        }
                    }
                }

                // Conditional GET headers from stale cache entry if available
                String prevEtag = null;
                String prevLastMod = null;
                Optional<ScrapedPageCache.CacheEntry> stale = pageCache != null ? pageCache.getEntry(url) : Optional.empty();
                if (incremental && stale.isPresent()) {
                    prevEtag = stale.get().etag();
                    prevLastMod = stale.get().lastModified();
                }

                DetailedScrapedPage scraped = scrapePageDetailed(url, prevEtag, prevLastMod);
                visited.add(url);

                if (scraped == null && stale.isPresent()) {
                    // 304 Not Modified — reuse cached content and refresh TTL
                    ScrapedPageCache.CacheEntry ce = stale.get();
                    cacheHits++;
                    DetailedScrapedPage reused = new DetailedScrapedPage(
                            url, ce.title(), ce.content(), ce.lastModified(), ce.etag(),
                            ce.sourceDate() != null ? ce.sourceDate() : sitemapLastMods.get(url),
                            ce.internalLinks() != null ? ce.internalLinks() : List.of(),
                            ce.pdfLinks() != null ? ce.pdfLinks() : List.of()
                    );
                    pages.add(reused);
                    mergePdfs(pdfMap, reused.pdfLinks());
                    if (pageCache != null) {
                        pageCache.touch(url);
                    }
                    if (item.depth() < depthCap) {
                        for (String next : reused.internalLinks()) {
                            enqueueUrl(next, item.depth() + 1, robots.disallowedPaths(), visited, queued, queue);
                        }
                    }
                    log.info("↩ [304   ] {}", reused.title());
                    continue;
                }

                if (scraped != null) {
                    networkScrapes++;
                    String effectiveDate = scraped.sourceDate() != null
                            ? scraped.sourceDate()
                            : sitemapLastMods.get(url);
                    DetailedScrapedPage enriched = new DetailedScrapedPage(
                            scraped.url(), scraped.title(), scraped.content(),
                            scraped.lastModified(), scraped.etag(), effectiveDate,
                            scraped.internalLinks(), scraped.pdfLinks()
                    );
                    pages.add(enriched);
                    mergePdfs(pdfMap, enriched.pdfLinks());

                    if (pageCache != null) {
                        pageCache.putDetailed(enriched, false);
                    }

                    if (item.depth() < depthCap) {
                        for (String next : enriched.internalLinks()) {
                            enqueueUrl(next, item.depth() + 1, robots.disallowedPaths(), visited, queued, queue);
                        }
                    }
                    log.info("✓ [SCRAPE] {} ({} chars, {} PDFs)",
                            enriched.title(), enriched.content().length(), enriched.pdfLinks().size());
                }

                if (crawlDelayMs > 0) {
                    Thread.sleep(crawlDelayMs);
                }

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Crawl interrupted", ie);
            } catch (Exception e) {
                visited.add(url); // mark attempted so broken links are not retried in queue
                errors++;
                String msg = url + " — " + e.getMessage();
                errorDetails.add(msg);
                log.warn("✗ Crawl/scrape skip {}: {}", url, e.getMessage());
            }
        }

        log.info("Crawl finished: {} pages visited ({} scraped, {} cache hits), {} unique PDFs discovered, {} errors",
                pages.size(), networkScrapes, cacheHits, pdfMap.size(), errors);

        return new CrawlOutcome(pages, new ArrayList<>(pdfMap.values()), cacheHits, networkScrapes, errors, errorDetails);
    }

    /* ─── Category & Department URL helpers ────────────────────────────── */

    public String inferCategory(String url) {
        if (url == null) return "General";
        String lower = url.toLowerCase();
        for (Map.Entry<String, String> entry : CATEGORY_PATTERNS.entrySet()) {
            if (lower.contains(entry.getKey())) return entry.getValue();
        }
        return "General";
    }

    public String inferDepartment(String url) {
        if (url == null) return "General";
        String lower = url.toLowerCase();
        for (Map.Entry<String, String> entry : DEPARTMENT_PATTERNS.entrySet()) {
            if (lower.contains(entry.getKey())) return entry.getValue();
        }
        return "General";
    }

    /* ─── URL Normalization & Filtering ────────────────────────────────── */

    /**
     * Normalizes an internal WCE URL to canonical HTTPS form without fragments
     * or tracking query parameters. Returns {@code null} if disallowed or invalid.
     */
    public String normalizeUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        String trimmed = rawUrl.trim();
        String lower = trimmed.toLowerCase();
        if (lower.startsWith("#") || lower.startsWith("mailto:")
                || lower.startsWith("tel:") || lower.startsWith("javascript:")) {
            return null;
        }

        // Strip fragment
        int hashIdx = trimmed.indexOf('#');
        if (hashIdx >= 0) {
            trimmed = trimmed.substring(0, hashIdx);
        }
        if (trimmed.isBlank()) return null;

        // Resolve relative path
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            if (!trimmed.startsWith("/")) {
                trimmed = "/" + trimmed;
            }
            trimmed = BASE_URL + trimmed;
        }

        // Encode raw spaces safely
        trimmed = trimmed.replace(" ", "%20");

        try {
            URI uri = URI.create(trimmed);
            String host = uri.getHost();
            if (host == null) return null;
            host = host.toLowerCase();
            if (!allowedHosts.contains(host)) {
                return null;
            }
            // Canonicalize www.walchandsangli.ac.in -> walchandsangli.ac.in
            String canonicalHost = "www.walchandsangli.ac.in".equals(host) ? "walchandsangli.ac.in" : host;
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            path = path.replaceAll("/{2,}", "/");

            // Strip noise query params while keeping legitimate ones
            String query = filterQueryString(uri.getRawQuery());

            // Ensure trailing slash for extensionless HTML paths when no query string
            if (query == null && !path.equals("/") && !path.endsWith("/")) {
                int lastSlash = path.lastIndexOf('/');
                String lastSegment = lastSlash >= 0 ? path.substring(lastSlash + 1) : path;
                if (!lastSegment.contains(".")) {
                    path = path + "/";
                }
            }

            return "https://" + canonicalHost + path + (query != null ? "?" + query : "");
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Normalizes a PDF URL belonging to the WCE domain (allowing subdomains of walchandsangli.ac.in).
     */
    public String normalizePdfUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        String trimmed = rawUrl.trim();
        int hashIdx = trimmed.indexOf('#');
        if (hashIdx >= 0) trimmed = trimmed.substring(0, hashIdx);
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            if (!trimmed.startsWith("/")) trimmed = "/" + trimmed;
            trimmed = BASE_URL + trimmed;
        }
        trimmed = encodeUrlPath(trimmed);
        try {
            URI uri = URI.create(trimmed);
            String host = uri.getHost();
            if (host == null) return null;
            host = host.toLowerCase();
            if (!allowedHosts.contains(host) && !host.endsWith(".walchandsangli.ac.in")) {
                return null;
            }
            String path = uri.getRawPath();
            if (path == null || !path.toLowerCase().endsWith(".pdf")) {
                return null;
            }
            String canonicalHost = "www.walchandsangli.ac.in".equals(host) ? "walchandsangli.ac.in" : host;
            return "https://" + canonicalHost + path + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String encodeUrlPath(String raw) {
        // Encode characters like spaces or parentheses in unescaped URLs while preserving existing %XX
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ') {
                sb.append("%20");
            } else if (c > 127) {
                sb.append(URLEncoder.encode(String.valueOf(c), StandardCharsets.UTF_8));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private String filterQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        List<String> kept = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isBlank()) continue;
            int eq = pair.indexOf('=');
            String key = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase();
            if ("s".equals(key)) {
                // Skip WordPress search result pages
                return null;
            }
            if (TRACKING_QUERY_PARAMS.contains(key) || key.startsWith("utm_")) {
                continue;
            }
            kept.add(pair);
        }
        return kept.isEmpty() ? null : String.join("&", kept);
    }

    private boolean isEligibleHtmlUrl(String normalizedUrl, Set<String> disallowedPaths) {
        if (normalizedUrl == null) return false;
        String lower = normalizedUrl.toLowerCase();
        if (lower.contains("?s=")) return false;

        for (String skip : CRAWL_SKIP_PATTERNS) {
            if (lower.contains(skip)) return false;
        }

        // Check path extension (ignoring query string)
        String pathOnly = lower;
        int qIdx = pathOnly.indexOf('?');
        if (qIdx >= 0) pathOnly = pathOnly.substring(0, qIdx);

        for (String ext : SKIP_EXTENSIONS) {
            if (pathOnly.endsWith(ext)) return false;
        }

        if (disallowedPaths != null && !disallowedPaths.isEmpty()) {
            try {
                String uriPath = URI.create(normalizedUrl).getRawPath();
                if (uriPath != null) {
                    for (String dis : disallowedPaths) {
                        if (!dis.isBlank() && uriPath.startsWith(dis)) {
                            return false;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        return true;
    }

    private void enqueueUrl(
            String normalizedUrl,
            int depth,
            Set<String> disallowedPaths,
            Set<String> visited,
            Set<String> queued,
            Deque<CrawlFrontierItem> queue) {
        if (normalizedUrl == null) return;
        if (visited.contains(normalizedUrl) || queued.contains(normalizedUrl)) return;
        if (!isEligibleHtmlUrl(normalizedUrl, disallowedPaths)) return;
        queued.add(normalizedUrl);
        queue.add(new CrawlFrontierItem(normalizedUrl, depth));
    }

    /* ─── Robots & XML Sitemap Discovery ───────────────────────────────── */

    private record RobotsInfo(Set<String> disallowedPaths, List<String> sitemaps) {}

    private RobotsInfo fetchRobotsInfo() {
        Set<String> disallowed = new LinkedHashSet<>();
        List<String> sitemaps = new ArrayList<>();
        try {
            Connection.Response resp = Jsoup.connect(BASE_URL + "/robots.txt")
                    .userAgent(USER_AGENT)
                    .timeout(8_000)
                    .ignoreHttpErrors(true)
                    .ignoreContentType(true)
                    .execute();
            if (resp.statusCode() < 400 && resp.body() != null) {
                parseRobotsTxt(resp.body(), disallowed, sitemaps);
            }
        } catch (Exception e) {
            log.debug("Could not fetch robots.txt: {}", e.getMessage());
        }
        return new RobotsInfo(disallowed, sitemaps);
    }

    void parseRobotsTxt(String body, Set<String> disallowed, List<String> sitemaps) {
        if (body == null || body.isBlank()) return;
        boolean applicableAgent = false;
        for (String rawLine : body.split("\\r?\\n")) {
            String line = rawLine.trim();
            int commentIdx = line.indexOf('#');
            if (commentIdx >= 0) line = line.substring(0, commentIdx).trim();
            if (line.isEmpty()) continue;

            String lower = line.toLowerCase();
            if (lower.startsWith("user-agent:")) {
                String agent = line.substring("user-agent:".length()).trim().toLowerCase();
                applicableAgent = "*".equals(agent) || agent.contains("wce-smartbot");
            } else if (applicableAgent && lower.startsWith("disallow:")) {
                String path = line.substring("disallow:".length()).trim();
                if (!path.isEmpty() && !"/".equals(path)) {
                    disallowed.add(path);
                }
            } else if (lower.startsWith("sitemap:")) {
                String sm = line.substring("sitemap:".length()).trim();
                if (!sm.isEmpty()) sitemaps.add(sm);
            }
        }
    }

    private Map<String, String> discoverSitemapUrls(List<String> robotSitemaps) {
        Map<String, String> discovered = new LinkedHashMap<>();
        Deque<String> sitemapQueue = new ArrayDeque<>();
        Set<String> seenSitemaps = new LinkedHashSet<>();

        for (String sm : robotSitemaps) {
            sitemapQueue.add(sm);
        }
        if (sitemapQueue.isEmpty()) {
            sitemapQueue.add(BASE_URL + "/sitemap_index.xml");
            sitemapQueue.add(BASE_URL + "/wp-sitemap.xml");
            sitemapQueue.add(BASE_URL + "/sitemap.xml");
        }

        int fetches = 0;
        while (!sitemapQueue.isEmpty() && fetches < MAX_SITEMAP_FETCHES) {
            String smUrl = sitemapQueue.poll();
            if (!seenSitemaps.add(smUrl)) continue;
            // Skip noisy author/tag taxonomy sitemaps
            String smLower = smUrl.toLowerCase();
            if (smLower.contains("author-sitemap") || smLower.contains("tag-sitemap")
                    || smLower.contains("post_tag")) {
                continue;
            }
            fetches++;
            try {
                Connection.Response resp = Jsoup.connect(smUrl)
                        .userAgent(USER_AGENT)
                        .timeout(10_000)
                        .ignoreHttpErrors(true)
                        .ignoreContentType(true)
                        .execute();
                if (resp.statusCode() >= 400 || resp.body() == null || resp.body().isBlank()) {
                    continue;
                }
                parseSitemapXml(resp.body(), discovered, sitemapQueue);
            } catch (Exception e) {
                log.debug("Sitemap skip {}: {}", smUrl, e.getMessage());
            }
        }
        return discovered;
    }

    void parseSitemapXml(String xml, Map<String, String> urlLastMods, Deque<String> nestedSitemaps) {
        if (xml == null || xml.isBlank()) return;
        Document xmlDoc = Jsoup.parse(xml, "", Parser.xmlParser());

        // Handle <sitemapindex>
        for (Element sm : xmlDoc.select("sitemap > loc")) {
            String childUrl = sm.text().trim();
            if (!childUrl.isEmpty() && nestedSitemaps != null) {
                nestedSitemaps.add(childUrl);
            }
        }

        // Handle <urlset>
        for (Element urlEl : xmlDoc.select("url")) {
            String loc = urlEl.selectFirst("loc") != null ? urlEl.selectFirst("loc").text().trim() : "";
            String normalized = normalizeUrl(loc);
            if (normalized != null && isEligibleHtmlUrl(normalized, Set.of())) {
                Element lmEl = urlEl.selectFirst("lastmod");
                String lastMod = lmEl != null ? lmEl.text().trim() : null;
                urlLastMods.putIfAbsent(normalized, (lastMod != null && !lastMod.isBlank()) ? lastMod : null);
            }
        }
    }

    /* ─── Link & Metadata Extraction ───────────────────────────────────── */

    private List<String> collectInternalHtmlLinks(Document doc) {
        Set<String> links = new LinkedHashSet<>();
        for (Element a : doc.select("a[href]")) {
            String normalized = normalizeUrl(a.attr("abs:href"));
            if (normalized != null && isEligibleHtmlUrl(normalized, Set.of())) {
                links.add(normalized);
            }
        }
        return new ArrayList<>(links);
    }

    private List<DiscoveredPdf> collectPdfLinks(Document doc, String pageUrl, String pageTitle) {
        Map<String, DiscoveredPdf> pdfs = new LinkedHashMap<>();
        for (Element a : doc.select("a[href]")) {
            String pdfUrl = normalizePdfUrl(a.attr("abs:href"));
            if (pdfUrl == null) continue;
            String anchorText = cleanInlineText(a.text());
            if (anchorText.isEmpty()) {
                anchorText = cleanInlineText(a.attr("title"));
            }
            DiscoveredPdf existing = pdfs.get(pdfUrl);
            if (existing == null || (isGenericAnchor(existing.anchorText()) && !isGenericAnchor(anchorText))) {
                pdfs.put(pdfUrl, new DiscoveredPdf(pdfUrl, anchorText, pageUrl, pageTitle));
            }
        }
        return new ArrayList<>(pdfs.values());
    }

    private void mergePdfs(Map<String, DiscoveredPdf> target, List<DiscoveredPdf> incoming) {
        if (incoming == null) return;
        for (DiscoveredPdf pdf : incoming) {
            if (pdf == null || pdf.pdfUrl() == null) continue;
            DiscoveredPdf existing = target.get(pdf.pdfUrl());
            if (existing == null || (isGenericAnchor(existing.anchorText()) && !isGenericAnchor(pdf.anchorText()))) {
                target.put(pdf.pdfUrl(), pdf);
            }
        }
    }

    private boolean isGenericAnchor(String text) {
        if (text == null || text.isBlank()) return true;
        String lower = text.trim().toLowerCase();
        return lower.equals("click here") || lower.equals("download") || lower.equals("view")
                || lower.equals("here") || lower.equals("link") || lower.equals("pdf")
                || lower.equals("open") || lower.equals("read more") || lower.length() < 4;
    }

    private String extractCanonicalUrl(Document doc, String fallbackUrl) {
        Element canonical = doc.selectFirst("link[rel=canonical]");
        if (canonical != null) {
            String norm = normalizeUrl(canonical.attr("abs:href"));
            if (norm != null) return norm;
        }
        return fallbackUrl;
    }

    private String extractSourceDate(Document doc, String httpLastModified) {
        String[] metaSelectors = {
                "meta[property=article:modified_time]",
                "meta[property=og:updated_time]",
                "meta[property=article:published_time]",
                "meta[name=last-modified]"
        };
        for (String sel : metaSelectors) {
            Element m = doc.selectFirst(sel);
            if (m != null) {
                String content = m.attr("content").trim();
                if (!content.isBlank()) {
                    return content.length() >= 10 ? content.substring(0, 10) : content;
                }
            }
        }
        Element timeEl = doc.selectFirst("time[datetime]");
        if (timeEl != null) {
            String dt = timeEl.attr("datetime").trim();
            if (!dt.isBlank()) {
                return dt.length() >= 10 ? dt.substring(0, 10) : dt;
            }
        }
        return (httpLastModified != null && !httpLastModified.isBlank()) ? httpLastModified : null;
    }

    String cleanPageTitle(String rawTitle, String url) {
        String title = rawTitle != null ? rawTitle : "";
        title = title
                .replace(" - Walchand College of Engineering", "")
                .replace(" – Walchand College of Engineering", "")
                .replace(" | Walchand College of Engineering", "")
                .replace(" - WCE Sangli", "")
                .trim();
        if (title.isEmpty()) title = "WCE Page";

        // Disambiguate generic page titles ("Overview", "Faculty") using department or URL slug
        if (GENERIC_TITLES.contains(title.toLowerCase()) && url != null) {
            String dept = inferDepartment(url);
            if (!"General".equals(dept)) {
                return dept + " Department — " + title;
            }
            String parentSlug = extractParentSlugTitle(url, title);
            if (parentSlug != null) {
                return parentSlug;
            }
        }
        return title;
    }

    private String extractParentSlugTitle(String url, String title) {
        try {
            String path = URI.create(url).getPath();
            if (path == null || "/".equals(path)) return null;
            String[] parts = Arrays.stream(path.split("/")).filter(s -> !s.isBlank()).toArray(String[]::new);
            if (parts.length >= 2) {
                String parent = humanizeSlug(parts[parts.length - 2]);
                if (!parent.equalsIgnoreCase(title)) {
                    return parent + " — " + title;
                }
            } else if (parts.length == 1 && "wce page".equalsIgnoreCase(title)) {
                return humanizeSlug(parts[0]);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String humanizeSlug(String slug) {
        String[] words = slug.replace('-', ' ').replace('_', ' ').trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" ");
            if (w.equalsIgnoreCase("wce") || w.equalsIgnoreCase("cdc") || w.equalsIgnoreCase("dte")) {
                sb.append(w.toUpperCase());
            } else {
                sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase());
            }
        }
        return sb.toString();
    }

    /* ─── Clean Recursive HTML Content Extraction ──────────────────────── */

    private String extractContent(Document doc) {
        Element target = null;
        for (String selector : CONTAINER_SELECTORS) {
            for (Element el : doc.select(selector)) {
                if (target == null || el.text().length() > target.text().length()) {
                    target = el;
                }
            }
        }
        if (target == null || doc.body() == null) {
            return target != null ? normalize(target.text()) : "";
        }

        String result = extractStructuredDom(target);
        if (result.length() < 120) {
            String fromBody = extractStructuredDom(doc.body());
            if (fromBody.length() > result.length()) {
                result = fromBody;
            }
            if (result.length() < 80) {
                result = doc.body().text();
            }
        }
        return cleanNoiseLines(normalize(result));
    }

    private String extractStructuredDom(Element root) {
        StringBuilder sb = new StringBuilder();
        Set<String> seenBlocks = new HashSet<>();
        walkNode(root, sb, seenBlocks);
        return sb.toString();
    }

    private void walkNode(Node node, StringBuilder sb, Set<String> seenBlocks) {
        if (node instanceof TextNode tn) {
            String txt = cleanInlineText(tn.text());
            if (txt.length() >= 3 && !isNoiseLine(txt)) {
                sb.append(txt).append("\n");
            }
            return;
        }
        if (!(node instanceof Element el)) return;

        String tag = el.tagName().toLowerCase();

        // Skip invisible/hidden nodes except Elementor/EAEL tabs & accordions
        if (isHiddenNonTab(el)) return;

        // 1. Tables — format as Markdown table and do NOT recurse
        if ("table".equals(tag)) {
            String tableMd = formatTableAsMarkdown(el);
            if (!tableMd.isBlank() && seenBlocks.add("TBL:" + tableMd)) {
                sb.append(tableMd);
            }
            return;
        }

        // 2. Headings (h1..h6 or Elementor heading wrapper without nested heading)
        if (tag.matches("h[1-6]") || (el.hasClass("elementor-heading-title") && el.select("h1,h2,h3,h4,h5,h6").isEmpty())) {
            String headingText = cleanInlineText(el.text());
            if (headingText.length() >= 2 && !isNoiseLine(headingText)) {
                String prefix = ("h3".equals(tag) || "h4".equals(tag) || "h5".equals(tag) || "h6".equals(tag))
                        ? "### " : "## ";
                String block = prefix + headingText;
                if (seenBlocks.add("HDR:" + block.toLowerCase())) {
                    sb.append("\n\n").append(block).append("\n");
                }
            }
            return;
        }

        // 3. List items
        if ("li".equals(tag)) {
            if (hasBlockChildren(el)) {
                for (Node child : el.childNodes()) {
                    walkNode(child, sb, seenBlocks);
                }
            } else {
                String itemText = formatInlineWithLinks(el);
                if (itemText.length() >= 3 && !isNoiseLine(itemText) && seenBlocks.add("LI:" + itemText)) {
                    sb.append("- ").append(itemText).append("\n");
                }
            }
            return;
        }

        // 4. Leaf text blocks (p, blockquote, figcaption, address, Elementor button/tab-title)
        if ("p".equals(tag) || "blockquote".equals(tag) || "figcaption".equals(tag)
                || "address".equals(tag) || el.hasClass("elementor-tab-title")) {
            if (hasBlockChildren(el)) {
                for (Node child : el.childNodes()) {
                    walkNode(child, sb, seenBlocks);
                }
            } else {
                String text = formatInlineWithLinks(el);
                if (text.length() >= 3 && !isNoiseLine(text) && seenBlocks.add("P:" + text)) {
                    if (el.hasClass("elementor-tab-title")) {
                        sb.append("\n### ").append(text).append("\n");
                    } else {
                        sb.append(text).append("\n");
                    }
                }
            }
            return;
        }

        // 5. Standalone meaningful link buttons / PDF links outside paragraphs & lists
        if ("a".equals(tag)) {
            String formattedLink = formatLinkElement(el);
            if (!formattedLink.isBlank() && !isNoiseLine(formattedLink) && seenBlocks.add("A:" + formattedLink)) {
                sb.append(formattedLink).append("\n");
            }
            return;
        }

        // 6. Generic containers (div, section, ul, ol, span, etc.) — recurse cleanly
        for (Node child : el.childNodes()) {
            walkNode(child, sb, seenBlocks);
        }
    }

    private boolean isHiddenNonTab(Element el) {
        if (el.hasAttr("hidden")) return true;
        String style = el.attr("style").toLowerCase().replace(" ", "");
        boolean isTabContent = el.hasClass("elementor-tab-content") || el.hasClass("eael-tab-content")
                || el.hasClass("elementor-accordion-item") || el.hasClass("elementor-tab-mobile-title");
        if (!isTabContent && style.contains("display:none")) {
            return true;
        }
        return "true".equalsIgnoreCase(el.attr("aria-hidden")) && !isTabContent;
    }

    private boolean hasBlockChildren(Element el) {
        for (Element child : el.children()) {
            String t = child.tagName().toLowerCase();
            if (t.equals("p") || t.equals("div") || t.equals("ul") || t.equals("ol")
                    || t.equals("table") || t.matches("h[1-6]") || t.equals("section")
                    || t.equals("article") || t.equals("blockquote")) {
                return true;
            }
        }
        return false;
    }

    private String formatInlineWithLinks(Element el) {
        StringBuilder out = new StringBuilder();
        for (Node child : el.childNodes()) {
            if (child instanceof TextNode tn) {
                out.append(tn.text());
            } else if (child instanceof Element ce) {
                if ("br".equalsIgnoreCase(ce.tagName())) {
                    out.append(" ");
                } else if ("a".equalsIgnoreCase(ce.tagName())) {
                    String linkOut = formatLinkElement(ce);
                    if (!linkOut.isBlank()) {
                        out.append(" ").append(linkOut).append(" ");
                    }
                } else {
                    out.append(formatInlineWithLinks(ce));
                }
            }
        }
        return cleanInlineText(out.toString());
    }

    private String formatLinkElement(Element a) {
        String text = cleanInlineText(a.text());
        String href = a.attr("abs:href").trim();
        if (text.isEmpty() && href.isEmpty()) return "";
        if (text.isEmpty()) return "";

        String pdfNorm = normalizePdfUrl(href);
        if (pdfNorm != null) {
            return text + " (" + pdfNorm + ")";
        }
        String htmlNorm = normalizeUrl(href);
        // Preserve URL inline for external WCE portals (ERP, admission portal) or descriptive links
        if (htmlNorm == null && href.startsWith("https://") && href.contains("walchandsangli.ac.in")) {
            return text + " (" + href + ")";
        }
        return text;
    }

    private String formatTableAsMarkdown(Element table) {
        StringBuilder sb = new StringBuilder("\n\n");
        Elements rows = table.select("tr");
        if (rows.isEmpty()) return "";

        int maxCols = 0;
        List<List<String>> grid = new ArrayList<>();

        for (Element row : rows) {
            Elements cells = row.select("> th, > td");
            if (cells.isEmpty()) {
                cells = row.select("th, td");
            }
            if (cells.isEmpty()) continue;

            List<String> rowCells = new ArrayList<>();
            for (Element cell : cells) {
                String txt = formatInlineWithLinks(cell).replace("|", "\\|");
                int colspan = 1;
                try {
                    String cs = cell.attr("colspan");
                    if (cs != null && !cs.isBlank()) {
                        colspan = Math.max(1, Math.min(20, Integer.parseInt(cs.trim())));
                    }
                } catch (NumberFormatException ignored) {}

                rowCells.add(txt);
                for (int c = 1; c < colspan; c++) {
                    rowCells.add("");
                }
            }
            maxCols = Math.max(maxCols, rowCells.size());
            grid.add(rowCells);
        }

        if (grid.isEmpty() || maxCols == 0) return "";

        for (int r = 0; r < grid.size(); r++) {
            List<String> row = grid.get(r);
            sb.append("| ");
            for (int c = 0; c < maxCols; c++) {
                String val = c < row.size() ? row.get(c) : "";
                sb.append(val).append(" | ");
            }
            sb.append("\n");

            if (r == 0) {
                sb.append("| ");
                for (int c = 0; c < maxCols; c++) {
                    sb.append("--- | ");
                }
                sb.append("\n");
            }
        }
        sb.append("\n");
        return sb.toString();
    }

    private String cleanInlineText(String raw) {
        if (raw == null) return "";
        return raw.replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
    }

    private boolean isNoiseLine(String line) {
        if (line == null || line.isBlank()) return true;
        String lower = line.trim().toLowerCase();
        if (NOISE_LINES.contains(lower)) return true;
        return lower.startsWith("lorem ipsum dolor sit amet");
    }

    private String cleanNoiseLines(String text) {
        String cleaned = LOREM_IPSUM_PATTERN.matcher(text).replaceAll("");
        StringBuilder sb = new StringBuilder();
        String prev = null;
        for (String line : cleaned.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && isNoiseLine(trimmed)) continue;
            if (!trimmed.isEmpty() && trimmed.equals(prev)) continue;
            sb.append(line).append("\n");
            if (!trimmed.isEmpty()) prev = trimmed;
        }
        return normalize(sb.toString());
    }

    private String normalize(String raw) {
        return raw
                .replaceAll("\\n{3,}", "\n\n")
                .replaceAll(" {2,}", " ")
                .trim();
    }
}
