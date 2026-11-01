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
import java.util.List;
import java.util.Set;

/**
 * Scrapes publicly accessible pages from the WCE website using Jsoup.
 * Extracts clean, structured text suitable for embedding.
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
    private static final String BASE_URL = "https://walchandsangli.ac.in";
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

    /* ─── Internals ────────────────────────────────────────────────────── */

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
                "h1, h2, h3, h4, h5, h6, p, li, td, th, " +
                ".elementor-text-editor, .elementor-heading-title, " +
                ".elementor-icon-list-text, .elementor-tab-title, " +
                ".elementor-tab-content, blockquote, figcaption, " +
                "address, .eael-tab-content");

        for (Element el : elements) {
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

    private String normalize(String raw) {
        return raw
                .replaceAll("\\n{3,}", "\n\n")
                .replaceAll(" {2,}", " ")
                .trim();
    }
}
