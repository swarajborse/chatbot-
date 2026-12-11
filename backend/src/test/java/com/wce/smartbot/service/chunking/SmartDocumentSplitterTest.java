package com.wce.smartbot.service.chunking;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SmartDocumentSplitterTest {

    @Test
    @DisplayName("Heading-aware chunking preserves section hierarchy in breadcrumb")
    void headingAwareBreadcrumbInjection() {
        SmartDocumentSplitter splitter = new SmartDocumentSplitter(300, 400, 50);

        Metadata meta = new Metadata();
        meta.put("title", "B.Tech Admissions");
        meta.put("academicYear", "2024-25");
        meta.put("department", "CE");

        String text = """
                # First Year B.Tech
                
                ## Fee Structure
                The approved fees for government aided courses is ₹86,225 per year.
                Tuition fee waiver is applicable for eligible students under TFWS.
                
                ### Required Documents
                1. MHT-CET / JEE Score card
                2. Caste Certificate if applicable
                3. Domicile certificate
                """;

        Document doc = Document.from(text, meta);
        List<TextSegment> segments = splitter.split(doc);

        assertFalse(segments.isEmpty());

        // Verify breadcrumbs
        boolean hasFeeBreadcrumb = segments.stream()
                .anyMatch(s -> s.text().contains("[B.Tech Admissions > Fee Structure"));
        assertTrue(hasFeeBreadcrumb, "Expected chunk with Fee Structure breadcrumb");

        boolean hasDocsBreadcrumb = segments.stream()
                .anyMatch(s -> s.text().contains("Required Documents") && s.metadata().getString("sectionHeading") != null);
        assertTrue(hasDocsBreadcrumb, "Expected chunk with Required Documents heading");

        // Verify metadata retention
        assertEquals("2024-25", segments.get(0).metadata().getString("academicYear"));
        assertEquals("CE", segments.get(0).metadata().getString("department"));
    }

    @Test
    @DisplayName("Table-aware chunking replicates table headers in every sliced chunk")
    void tableAwareHeaderReplication() {
        // Use a small target size so the table is forced to split across chunks
        SmartDocumentSplitter splitter = new SmartDocumentSplitter(200, 250, 20);

        Metadata meta = new Metadata();
        meta.put("title", "IT Faculty Directory");
        meta.put("department", "IT");

        StringBuilder tableBuilder = new StringBuilder();
        tableBuilder.append("## Faculty List\n\n");
        tableBuilder.append("| Sr | Faculty Name | Designation | Qualification |\n");
        tableBuilder.append("| --- | --- | --- | --- |\n");
        for (int i = 1; i <= 10; i++) {
            tableBuilder.append(String.format("| %d | Professor Name %d | Assistant Professor | Ph.D. in Computer Science |\n", i, i));
        }

        Document doc = Document.from(tableBuilder.toString(), meta);
        List<TextSegment> segments = splitter.split(doc);

        assertTrue(segments.size() > 1, "Expected table to be split into multiple chunks due to length");

        // EVERY segment that contains table rows MUST contain the header row and separator!
        for (TextSegment seg : segments) {
            String text = seg.text();
            if (text.contains("Professor Name")) {
                assertTrue(text.contains("| Sr | Faculty Name | Designation | Qualification |"),
                        "Every sliced table chunk must contain the column header row! Failed in: " + text);
                assertTrue(text.contains("| --- | --- | --- | --- |"),
                        "Every sliced table chunk must contain the separator line! Failed in: " + text);
                assertEquals("true", seg.metadata().getString("isTable"));
            }
        }
    }

    @Test
    @DisplayName("PDF page numbers are preserved across chunks")
    void pdfPageNumberPreservation() {
        SmartDocumentSplitter splitter = new SmartDocumentSplitter(500, 600, 50);

        Metadata meta = new Metadata();
        meta.put("title", "Academic Ordinances");
        meta.put("pageNumber", "14");
        meta.put("documentType", "PDF");

        String text = """
                ## Examination Regulations
                A student having backlog in not more than 4 courses is eligible for ATKT.
                Students must submit their exam forms before the published deadline.
                """;

        Document doc = Document.from(text, meta);
        List<TextSegment> segments = splitter.split(doc);

        assertFalse(segments.isEmpty());
        for (TextSegment s : segments) {
            assertEquals("14", s.metadata().getString("pageNumber"));
            assertTrue(s.text().contains("Page 14"));
        }
    }
}

