package com.wce.smartbot.service;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.security.Security;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Scrapes publicly accessible pages from the WCE website using Jsoup.
 * Extracts clean, structured text suitable for embedding.
 *
 * <p>Also provides:
 * <ul>
 *   <li>{@link #inferCategory(String)} — maps a URL to a broad topic category.</li>
 *   <li>{@link #inferDepartment(String)} — maps a URL to a department abbreviation.</li>
 *   <li>{@link #crawlFromSeed(String, int)} — BFS crawler that discovers additional pages.</li>
 * </ul>
 */
@Service
public class WebScraperService {

    static {
        // walchandsangli.ac.in serves only its leaf certificate, so Java must fetch the
        // missing Sectigo intermediate via AIA. Modern JDKs deny AIA fetches by default
        // (deny-all allowedAIALocations filter), which breaks the handshake. Allow exactly
        // the one CA issuer URL this site needs — the fetched cert still has to chain to a
        // root already trusted by the JDK, so this does not weaken validation.
        Security.setProperty("com.sun.security.allowedAIALocations",
                "http://crt.sectigo.com/SectigoPublicServerAuthenticationCADVR36.crt");
        System.setProperty("com.sun.security.enableAIAcaIssuers", "true");
    }

    private static final Logger log = LoggerFactory.getLogger(WebScraperService.class);
    static final String BASE_URL = "https://walchandsangli.ac.in";
    private static final int TIMEOUT_MS = 15_000;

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
            ".rank-math-breadcrumb"
    );

    /** Candidate content containers, checked in order of richness (most text wins). */
    private static final String[] CONTAINER_SELECTORS = {
            "main", ".site-content", "article", "#content", ".elementor"
    };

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

    // ── URL path segments to skip during BFS crawl ──────────────────────
    private static final Set<String> CRAWL_SKIP_PATTERNS = Set.of(
            "/wp-admin", "/wp-login", "/wp-json", "/wp-content",
            "/feed", "/sitemap", "/xmlrpc",
            "#", "mailto:", "tel:", "javascript:",
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg",
            ".zip", ".rar", ".exe", ".mp4", ".mp3"
    );

    /* ─── Scraped-page value object ────────────────────────────────────── */

    public record ScrapedPage(String url, String title, String content) {}

    /* ─── Public API ───────────────────────────────────────────────────── */

    public ScrapedPage scrapePage(String url) throws IOException {
        String fullUrl = url.startsWith("http") ? url : BASE_URL + url;
        log.info("Scraping: {}", fullUrl);

        Document doc = Jsoup.connect(fullUrl)
                .userAgent("WCE-SmartBot/1.0 (Educational Chatbot)")
                .timeout(TIMEOUT_MS)
                .followRedirects(true)
                .get();

        String title = doc.title()
                .replace(" - Walchand College of Engineering", "")
                .replace(" – Walchand College of Engineering", "")
                .trim();
        if (title.isEmpty()) title = "WCE Page";

        // Remove noisy elements
        for (String selector : REMOVE_SELECTORS) {
            doc.select(selector).remove();
        }

        String content = extractContent(doc);
        return new ScrapedPage(fullUrl, title, content);
    }

    /**
     * Returns the default set of WCE URLs to scrape.
     * All paths verified against the live site (200 OK).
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

                // Departments (hub + content-rich overview pages)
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

                // Department faculty pages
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

                // New programmes & contact
                "/master-of-business-administration/",
                "/bachelor-of-design/",
                "/integrated-b-tech-m-tech-programme/",
                "/communication/",

                // Research & development
                "/research-development/",

                // Anti-ragging & grievance
                "/anti-ragging/",

                // Alumni
                "/alumni/",

                // Library
                "/campus-life/library/"
        );
    }

    /**
     * BFS crawler starting from {@code seedPath}.
     *
     * <p>Fetches each page, collects all internal links whose paths have not
     * been visited yet and are not on the skip-list, and enqueues them until
     * either the queue is exhausted or {@code maxPages} have been collected.
     *
     * @param seedPath relative path (e.g. {@code "/"}) or full URL
     * @param maxPages hard upper bound on discovered page count
     * @return ordered list of absolute URLs ready to pass to {@link #scrapePage}
     */
    public List<String> crawlFromSeed(String seedPath, int maxPages) {
        String seedUrl = seedPath.startsWith("http") ? seedPath : BASE_URL + seedPath;
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(seedUrl);

        while (!queue.isEmpty() && visited.size() < maxPages) {
            String current = queue.poll();
            if (visited.contains(current)) continue;

            try {
                Document doc = Jsoup.connect(current)
                        .userAgent("WCE-SmartBot/1.0 (Educational Chatbot)")
                        .timeout(TIMEOUT_MS)
                        .followRedirects(true)
                        .get();

                visited.add(current);
                log.debug("Crawled [{}/{}]: {}", visited.size(), maxPages, current);

                for (Element link : doc.select("a[href]")) {
                    String href = link.attr("abs:href");
                    if (isEligibleLink(href) && !visited.contains(href)) {
                        queue.add(href);
                    }
                }

                // polite delay
                Thread.sleep(300);

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("Crawl skip {}: {}", current, e.getMessage());
            }
        }

        log.info("Crawl complete: {} pages discovered from {}", visited.size(), seedUrl);
        return new ArrayList<>(visited);
    }

    /**
     * Infers a broad topic category from a URL.
     * Returns {@code "General"} when no pattern matches.
     */
    public String inferCategory(String url) {
        if (url == null) return "General";
        String lower = url.toLowerCase();
        for (Map.Entry<String, String> entry : CATEGORY_PATTERNS.entrySet()) {
            if (lower.contains(entry.getKey())) return entry.getValue();
        }
        return "General";
    }

    /**
     * Infers a department abbreviation from a URL.
     * Returns {@code "General"} when the URL is not department-specific.
     */
    public String inferDepartment(String url) {
        if (url == null) return "General";
        String lower = url.toLowerCase();
        for (Map.Entry<String, String> entry : DEPARTMENT_PATTERNS.entrySet()) {
            if (lower.contains(entry.getKey())) return entry.getValue();
        }
        return "General";
    }

    /* ─── Internals ────────────────────────────────────────────────────── */

    private boolean isEligibleLink(String href) {
        if (href == null || href.isBlank()) return false;
        // Must belong to the WCE domain
        if (!href.startsWith(BASE_URL)) return false;
        // Strip skip patterns
        String lower = href.toLowerCase();
        for (String skip : CRAWL_SKIP_PATTERNS) {
            if (lower.contains(skip)) return false;
        }
        return true;
    }

    private String extractContent(Document doc) {
        // Pick the candidate container with the most text — first-match can select an
        // empty wrapper (e.g. a bare <main> or stray .elementor section on hub pages).
        Element target = null;
        for (String selector : CONTAINER_SELECTORS) {
            for (Element el : doc.select(selector)) {
                if (target == null || el.text().length() > target.text().length()) {
                    target = el;
                }
            }
        }
        if (target == null || doc.body() == null) {
            return target != null ? target.text() : "";
        }

        String result = extractStructured(target);

        // Fallback: hub pages (Admissions, department landings) put their real content
        // outside the picked container — retry against the whole body before giving up.
        if (result.length() < 100) {
            String fromBody = extractStructured(doc.body());
            if (fromBody.length() > result.length()) {
                result = fromBody;
            }
            if (result.length() < 100) {
                result = doc.body().text();
            }
        }
        return normalize(result);
    }

    private String extractStructured(Element target) {
        StringBuilder sb = new StringBuilder();

        Elements elements = target.select(
                "h1, h2, h3, h4, h5, h6, p, li, table, " +
                ".elementor-text-editor, .elementor-heading-title, " +
                ".elementor-icon-list-text, .elementor-tab-title, " +
                ".elementor-tab-content, blockquote, figcaption, " +
                "address, .eael-tab-content");

        for (Element el : elements) {
            // Avoid extracting cell contents separately if they are already inside a table
            if (!el.tagName().equals("table") && el.parents().is("table")) {
                continue;
            }

            if (el.tagName().equals("table")) {
                sb.append(formatTableAsMarkdown(el));
                continue;
            }

            String text = el.ownText().trim();
            if (text.isEmpty()) {
                text = el.text().trim();
            }
            if (text.length() < 3) continue;

            String tagName = el.tagName();
            if (tagName.matches("h[1-6]")) {
                sb.append("\n\n## ").append(text).append("\n");
            } else {
                sb.append(text).append("\n");
            }
        }
        return sb.toString();
    }

    private String formatTableAsMarkdown(Element table) {
        StringBuilder sb = new StringBuilder("\n\n");
        Elements rows = table.select("tr");
        if (rows.isEmpty()) return "";

        for (int r = 0; r < rows.size(); r++) {
            Element row = rows.get(r);
            Elements cells = row.select("th, td");
            if (cells.isEmpty()) continue;

            sb.append("| ");
            for (Element cell : cells) {
                String txt = cell.text().trim().replace("|", "\\|").replaceAll("\\s+", " ");
                sb.append(txt).append(" | ");
            }
            sb.append("\n");

            if (r == 0) {
                sb.append("| ");
                for (int c = 0; c < cells.size(); c++) {
                    sb.append("--- | ");
                }
                sb.append("\n");
            }
        }
        sb.append("\n");
        return sb.toString();
    }

    private String normalize(String raw) {
        return raw
                .replaceAll("\\n{3,}", "\n\n")
                .replaceAll(" {2,}", " ")
                .trim();
    }
}
