package com.wce.smartbot.service;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class WebScraperServiceTest {

    private WebScraperService scraper;

    @BeforeEach
    void setUp() {
        scraper = new WebScraperService();
    }

    @Test
    @DisplayName("Normalizes relative, www, http, fragment, and tracking query URLs consistently")
    void normalizeUrl_canonicalizesVariants() {
        assertThat(scraper.normalizeUrl("/admissions/first-year-btech"))
                .isEqualTo("https://walchandsangli.ac.in/admissions/first-year-btech/");
        assertThat(scraper.normalizeUrl("http://www.walchandsangli.ac.in/about/director#bio"))
                .isEqualTo("https://walchandsangli.ac.in/about/director/");
        assertThat(scraper.normalizeUrl("https://walchandsangli.ac.in/campus-life/hostels-cl/?share=facebook&utm_source=x"))
                .isEqualTo("https://walchandsangli.ac.in/campus-life/hostels-cl/");
        assertThat(scraper.normalizeUrl("https://external-site.com/page")).isNull();
        assertThat(scraper.normalizeUrl("mailto:info@walchandsangli.ac.in")).isNull();
    }

    @Test
    @DisplayName("Parses Elementor HTML without nested duplicate text, strips noise, and captures PDF links")
    void parseDocument_extractsCleanContentAndPdfs() {
        String html = """
                <html>
                  <head>
                    <title>Faculty - Walchand College of Engineering</title>
                    <meta property="article:modified_time" content="2026-08-10T10:00:00+05:30"/>
                  </head>
                  <body>
                    <header><nav><a href="/admissions/">Admissions</a></nav></header>
                    <main>
                      <div class="elementor-text-editor">
                        <h2>Faculty Directory</h2>
                        <p>The department has experienced Ph.D. faculty members.</p>
                        <ul>
                          <li><span class="elementor-icon-list-text">Dr. A. B. Kulkarni — Professor</span></li>
                        </ul>
                        <table>
                          <tr><th>Sr.</th><th>Document</th></tr>
                          <tr><td>1</td><td><a href="/wp-content/uploads/Fee Structure 2026-27.pdf">FY BTech Fee Structure 2026-27</a></td></tr>
                        </table>
                      </div>
                      <div class="elementor-share-buttons">Share this page</div>
                      <p>Lorem ipsum dolor sit amet, consectetur adipiscing elit.</p>
                    </main>
                    <footer><p>Follow Us</p></footer>
                  </body>
                </html>
                """;

        Document doc = Jsoup.parse(html, "https://walchandsangli.ac.in/department-of-computer-engineering/faculty/");
        WebScraperService.DetailedScrapedPage page = scraper.parseDocument(
                doc,
                "https://walchandsangli.ac.in/department-of-computer-engineering/faculty/",
                null,
                null);

        assertThat(page.title()).isEqualTo("CE Department — Faculty");
        assertThat(page.sourceDate()).isEqualTo("2026-08-10");
        assertThat(page.internalLinks()).contains("https://walchandsangli.ac.in/admissions/");
        assertThat(page.pdfLinks()).hasSize(1);
        assertThat(page.pdfLinks().get(0).pdfUrl())
                .isEqualTo("https://walchandsangli.ac.in/wp-content/uploads/Fee%20Structure%202026-27.pdf");
        assertThat(page.pdfLinks().get(0).anchorText()).isEqualTo("FY BTech Fee Structure 2026-27");

        // Verify list item was NOT duplicated by parent .elementor-text-editor + li + span
        int occurrences = page.content().split("Dr\\. A\\. B\\. Kulkarni", -1).length - 1;
        assertThat(occurrences).isEqualTo(1);
        assertThat(page.content()).doesNotContain("Share this page");
        assertThat(page.content()).doesNotContain("Lorem ipsum");
        assertThat(page.content()).contains("| Sr. | Document |");
    }

    @Test
    @DisplayName("Parses robots.txt disallow rules and sitemap directives")
    void parseRobotsTxt_extractsRules() {
        String robots = """
                User-agent: *
                Disallow: /wp-admin/
                Disallow: /private/
                Sitemap: https://walchandsangli.ac.in/sitemap_index.xml
                """;
        Set<String> disallowed = new LinkedHashSet<>();
        List<String> sitemaps = new ArrayList<>();
        scraper.parseRobotsTxt(robots, disallowed, sitemaps);

        assertThat(disallowed).containsExactly("/wp-admin/", "/private/");
        assertThat(sitemaps).containsExactly("https://walchandsangli.ac.in/sitemap_index.xml");
    }

    @Test
    @DisplayName("Parses sitemap index and urlset XML with lastmod dates")
    void parseSitemapXml_extractsUrlsAndLastMod() {
        String indexXml = """
                <sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
                  <sitemap><loc>https://walchandsangli.ac.in/page-sitemap.xml</loc></sitemap>
                </sitemapindex>
                """;
        String urlsetXml = """
                <urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
                  <url>
                    <loc>https://walchandsangli.ac.in/campus-life/library/</loc>
                    <lastmod>2026-09-01T12:00:00Z</lastmod>
                  </url>
                  <url>
                    <loc>https://walchandsangli.ac.in/wp-content/uploads/doc.pdf</loc>
                  </url>
                </urlset>
                """;

        Map<String, String> urls = new LinkedHashMap<>();
        Deque<String> nested = new ArrayDeque<>();
        scraper.parseSitemapXml(indexXml, urls, nested);
        assertThat(nested).containsExactly("https://walchandsangli.ac.in/page-sitemap.xml");

        scraper.parseSitemapXml(urlsetXml, urls, nested);
        assertThat(urls).containsEntry("https://walchandsangli.ac.in/campus-life/library/", "2026-09-01T12:00:00Z");
        assertThat(urls).doesNotContainKey("https://walchandsangli.ac.in/wp-content/uploads/doc.pdf");
    }
}
