package com.wce.smartbot.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovers PDF links on WCE HTML pages and extracts their text content
 * page-by-page using Apache PDFBox.
 *
 * <p>Each {@link PdfPage} represents one physical page from a PDF document.
 * The ingestion pipeline chunks these pages and attaches {@code pageNumber},
 * {@code sourceFile}, and {@code documentType=PDF} metadata to every chunk.
 */
@Service
public class PdfScraperService {

    private static final Logger log = LoggerFactory.getLogger(PdfScraperService.class);

    /** Maximum size of a single PDF to download (20 MB). */
    private static final long MAX_PDF_BYTES = 20 * 1024 * 1024;

    private static final int TIMEOUT_MS = 20_000;

    /* ─── Value objects ─────────────────────────────────────────────────── */

    /**
     * A single page extracted from a PDF.
     *
     * @param pdfUrl     The absolute URL of the source PDF.
     * @param sourceFile Filename portion of the URL (e.g. {@code placement-report-2025.pdf}).
     * @param title      Derived title: filename without extension.
     * @param pageNumber 1-based page number within the PDF.
     * @param content    Plain text extracted from this page.
     */
    public record PdfPage(
            String pdfUrl,
            String sourceFile,
            String title,
            int pageNumber,
            String content
    ) {}

    /* ─── Public API ────────────────────────────────────────────────────── */

    /**
     * Discovers PDF links on the given HTML pages and downloads + extracts
     * each permitted PDF.
     *
     * @param htmlUrls absolute URLs of already-scraped HTML pages to mine for PDF links
     * @return all extracted PDF pages, in discovery order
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
                Thread.sleep(500); // polite delay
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
     * Extracts text page-by-page from a single PDF URL.
     *
     * @param pdfUrl absolute URL of the PDF
     * @return one {@link PdfPage} per non-blank page
     */
    public List<PdfPage> extractFromUrl(String pdfUrl) throws IOException {
        String filename = extractFilename(pdfUrl);
        String title    = filenameToTitle(filename);

        URL url = URI.create(pdfUrl).toURL();
        byte[] pdfBytes;

        try (InputStream in = url.openStream()) {
            pdfBytes = in.readNBytes((int) MAX_PDF_BYTES);
        }

        List<PdfPage> pages = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            int total = doc.getNumberOfPages();
            PDFTextStripper stripper = new PDFTextStripper();

            for (int p = 1; p <= total; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text = stripper.getText(doc).trim();

                if (text.length() < 30) continue; // skip blank / header-only pages

                pages.add(new PdfPage(pdfUrl, filename, title, p, normalize(text)));
            }
        }
        return pages;
    }

    /* ─── Internals ─────────────────────────────────────────────────────── */

    /**
     * Scrapes each HTML page for {@code <a href="...pdf">} links that belong
     * to the WCE domain.
     */
    private Set<String> discoverPdfLinks(List<String> htmlUrls) {
        Set<String> found = new LinkedHashSet<>();
        for (String htmlUrl : htmlUrls) {
            try {
                Document doc = Jsoup.connect(htmlUrl)
                        .userAgent("WCE-SmartBot/1.0 (Educational Chatbot)")
                        .timeout(TIMEOUT_MS)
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

    /** True when the link is a WCE-hosted PDF. */
    private boolean isPermittedPdf(String href) {
        if (href == null || href.isBlank()) return false;
        String lower = href.toLowerCase();
        return lower.contains("walchandsangli.ac.in") && lower.endsWith(".pdf");
    }

    private String extractFilename(String url) {
        int slash = url.lastIndexOf('/');
        String name = (slash >= 0 && slash < url.length() - 1)
                ? url.substring(slash + 1)
                : url;
        // Strip query string if any
        int q = name.indexOf('?');
        return q >= 0 ? name.substring(0, q) : name;
    }

    /** Converts {@code placement-report-2025.pdf} → {@code Placement Report 2025}. */
    private String filenameToTitle(String filename) {
        String base = filename.replaceAll("(?i)\\.pdf$", "");
        return base.replace('-', ' ').replace('_', ' ').trim();
    }

    private String normalize(String raw) {
        return raw
                .replaceAll("\\n{3,}", "\n\n")
                .replaceAll(" {2,}", " ")
                .trim();
    }
}

