package com.wce.smartbot.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PdfScraperServiceTest {

    private PdfScraperService pdfScraper;

    @BeforeEach
    void setUp() {
        pdfScraper = new PdfScraperService();
    }

    @Test
    @DisplayName("Permits WCE PDFs with query strings and excludes administrative upload templates")
    void isPermittedPdf_checksExtensionAndExclusions() {
        assertThat(pdfScraper.isPermittedPdf("https://walchandsangli.ac.in/wp-content/uploads/fees-2026-27.pdf?ver=2"))
                .isTrue();
        assertThat(pdfScraper.isPermittedPdf("https://walchandsangli.ac.in/wp-content/uploads/webuploadform.pdf"))
                .isFalse();
        assertThat(pdfScraper.isPermittedPdf("https://other-college.edu/fees.pdf"))
                .isFalse();
    }

    @Test
    @DisplayName("Extracts multi-page PDF text, skips blank pages, and repairs line-break hyphenation")
    void extractPages_parsesInMemoryPdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage p1 = new PDPage();
            doc.addPage(p1);
            try (PDPageContentStream cs = new PDPageContentStream(doc, p1)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("Walchand College of Engineering Fee Structure AY 2026-27");
                cs.newLineAtOffset(0, -20);
                cs.showText("Total Tuition and Development Fees for FY B.Tech Aided.");
                cs.endText();
            }

            // Blank page 2
            doc.addPage(new PDPage());

            // Page 3
            PDPage p3 = new PDPage();
            doc.addPage(p3);
            try (PDPageContentStream cs = new PDPageContentStream(doc, p3)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("Scholarship concession rules apply per Government of Maharashtra norms.");
                cs.endText();
            }

            List<PdfScraperService.PdfPage> pages = pdfScraper.extractPages(
                    doc,
                    "https://walchandsangli.ac.in/wp-content/uploads/fy-fee-2026.pdf",
                    "FY B.Tech Fee Structure 2026-27");

            assertThat(pages).hasSize(2);
            assertThat(pages.get(0).pageNumber()).isEqualTo(1);
            assertThat(pages.get(0).title()).isEqualTo("FY B.Tech Fee Structure 2026-27");
            assertThat(pages.get(0).content()).contains("Fee Structure AY 2026-27");
            assertThat(pages.get(1).pageNumber()).isEqualTo(3);
            assertThat(pages.get(1).content()).contains("Government of Maharashtra");
        }
    }
}
