package com.wce.smartbot.service.chunking;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structure-aware and table-preserving document splitter.
 *
 * <h3>Capabilities</h3>
 * <ul>
 *   <li><b>Hard Total Length Cap</b>: Accounts for the injected contextual breadcrumb prefix
 *       before slicing prose or tables so total emitted chunks remain strictly within
 *       {@code maxChunkSize} (preventing silent truncation in 256-token embedding models).</li>
 *   <li><b>Overlap Support</b>: Carries {@code chunkOverlap} sentence/word tail across
 *       contiguous prose slices within the same section.</li>
 *   <li><b>Table-Preserving</b>: Slices Markdown tables row-by-row, re-injecting the table
 *       header + separator in every chunk.</li>
 *   <li><b>Stub Merging &amp; Section AY Scoping</b>: Avoids tiny 40-char stub chunks from
 *       hero metric headings and scopes chunk-level {@code academicYear} when headings
 *       explicitly specify a year.</li>
 * </ul>
 */
public class SmartDocumentSplitter implements DocumentSplitter {

    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,6})\\s+(.+)$");
    private static final Pattern TABLE_ROW_PATTERN = Pattern.compile("^\\s*\\|.*\\|\\s*$");
    private static final Pattern TABLE_SEPARATOR_PATTERN = Pattern.compile("^\\s*\\|\\s*[-:]{2,}.*\\|\\s*$");
    private static final Pattern AY_PATTERN = Pattern.compile(
            "\\b(20[12]\\d)\\s*[-–/]\\s*(20[12]\\d|\\d{2})\\b");
    private static final int MIN_STANDALONE_CHUNK_CHARS = 100;

    private final int targetChunkSize;
    private final int maxChunkSize;
    private final int chunkOverlap;

    public SmartDocumentSplitter() {
        this(800, 1000, 100);
    }

    public SmartDocumentSplitter(int targetChunkSize, int maxChunkSize, int chunkOverlap) {
        this.targetChunkSize = Math.max(200, targetChunkSize);
        this.maxChunkSize = Math.max(this.targetChunkSize + 100, maxChunkSize);
        this.chunkOverlap = Math.max(0, Math.min(chunkOverlap, this.targetChunkSize / 2));
    }

    @Override
    public List<TextSegment> split(Document document) {
        if (document == null || document.text() == null || document.text().isBlank()) {
            return List.of();
        }

        String rawText = document.text();
        Metadata baseMetadata = document.metadata();

        String docTitle = getMetadataString(baseMetadata, "title", "WCE Document");
        String docAcademicYear = getMetadataString(baseMetadata, "academicYear", "General");
        String department = getMetadataString(baseMetadata, "department", "General");
        String pageNumber = getMetadataString(baseMetadata, "pageNumber", null);

        List<TextSegment> segments = new ArrayList<>();
        List<String> lines = Arrays.asList(rawText.split("\\r?\\n"));

        String currentH2 = "";
        String currentH3 = "";
        StringBuilder textBuffer = new StringBuilder();
        int chunkSeq = 0;

        int i = 0;
        while (i < lines.size()) {
            String line = lines.get(i).trim();

            // 1. Heading
            Matcher headingMatcher = HEADING_PATTERN.matcher(line);
            if (headingMatcher.matches()) {
                int level = headingMatcher.group(1).length();
                String headingTitle = headingMatcher.group(2).trim();

                // Merge tiny hero-card snippets into buffer rather than emitting 40-char orphan chunks
                if (textBuffer.length() >= MIN_STANDALONE_CHUNK_CHARS) {
                    String ay = resolveSectionYear(docAcademicYear, currentH2, currentH3);
                    chunkSeq = emitProseWithBudget(segments, textBuffer.toString().trim(), docTitle,
                            currentH2, currentH3, ay, department, pageNumber, baseMetadata, chunkSeq);
                    textBuffer.setLength(0);
                } else if (textBuffer.length() > 0) {
                    // Carry small preceding snippet forward under the upcoming section separator
                    textBuffer.append("\n\n");
                }

                if (level == 1) {
                    currentH2 = "";
                    currentH3 = "";
                } else if (level == 2) {
                    currentH2 = headingTitle;
                    currentH3 = "";
                } else {
                    currentH3 = headingTitle;
                }
                if (textBuffer.length() > 0) {
                    textBuffer.append(headingTitle).append(": ");
                }
                i++;
                continue;
            }

            // 2. Markdown Table
            if (isTableStart(lines, i)) {
                if (textBuffer.length() > 0) {
                    String ay = resolveSectionYear(docAcademicYear, currentH2, currentH3);
                    chunkSeq = emitProseWithBudget(segments, textBuffer.toString().trim(), docTitle,
                            currentH2, currentH3, ay, department, pageNumber, baseMetadata, chunkSeq);
                    textBuffer.setLength(0);
                }

                List<String> tableLines = new ArrayList<>();
                while (i < lines.size() && TABLE_ROW_PATTERN.matcher(lines.get(i).trim()).matches()) {
                    tableLines.add(lines.get(i).trim());
                    i++;
                }

                String ay = resolveSectionYear(docAcademicYear, currentH2, currentH3);
                chunkSeq = splitTable(segments, tableLines, docTitle, currentH2, currentH3,
                        ay, department, pageNumber, baseMetadata, chunkSeq);
                continue;
            }

            // 3. Prose / list line
            if (line.isEmpty()) {
                int prefixLen = buildContextPrefix(docTitle, currentH2, currentH3,
                        resolveSectionYear(docAcademicYear, currentH2, currentH3), department, pageNumber).length();
                if (prefixLen + textBuffer.length() >= targetChunkSize) {
                    String ay = resolveSectionYear(docAcademicYear, currentH2, currentH3);
                    chunkSeq = emitProseWithBudget(segments, textBuffer.toString().trim(), docTitle,
                            currentH2, currentH3, ay, department, pageNumber, baseMetadata, chunkSeq);
                    textBuffer.setLength(0);
                } else if (textBuffer.length() > 0 && !textBuffer.toString().endsWith("\n\n")) {
                    textBuffer.append("\n\n");
                }
            } else {
                if (textBuffer.length() > 0 && !textBuffer.toString().endsWith("\n") && !textBuffer.toString().endsWith(": ")) {
                    textBuffer.append("\n");
                }
                textBuffer.append(line);
                int prefixLen = buildContextPrefix(docTitle, currentH2, currentH3,
                        resolveSectionYear(docAcademicYear, currentH2, currentH3), department, pageNumber).length();
                if (prefixLen + textBuffer.length() >= targetChunkSize && textBuffer.length() >= MIN_STANDALONE_CHUNK_CHARS) {
                    String ay = resolveSectionYear(docAcademicYear, currentH2, currentH3);
                    String tail = extractOverlapTail(textBuffer.toString());
                    chunkSeq = emitProseWithBudget(segments, textBuffer.toString().trim(), docTitle,
                            currentH2, currentH3, ay, department, pageNumber, baseMetadata, chunkSeq);
                    textBuffer.setLength(0);
                    if (!tail.isBlank() && prefixLen + tail.length() + 50 < maxChunkSize) {
                        textBuffer.append(tail);
                    }
                }
            }
            i++;
        }

        if (textBuffer.length() > 0) {
            String ay = resolveSectionYear(docAcademicYear, currentH2, currentH3);
            emitProseWithBudget(segments, textBuffer.toString().trim(), docTitle,
                    currentH2, currentH3, ay, department, pageNumber, baseMetadata, chunkSeq);
        }

        return segments;
    }

    private boolean isTableStart(List<String> lines, int index) {
        if (index >= lines.size()) return false;
        String line0 = lines.get(index).trim();
        if (!TABLE_ROW_PATTERN.matcher(line0).matches()) return false;
        if (index + 1 < lines.size()) {
            return TABLE_SEPARATOR_PATTERN.matcher(lines.get(index + 1).trim()).matches();
        }
        return false;
    }

    private int splitTable(List<TextSegment> segments,
                           List<String> tableLines,
                           String docTitle,
                           String currentH2,
                           String currentH3,
                           String academicYear,
                           String department,
                           String pageNumber,
                           Metadata baseMetadata,
                           int chunkSeq) {
        if (tableLines.size() < 2) return chunkSeq;

        String prefix = buildContextPrefix(docTitle, currentH2, currentH3, academicYear, department, pageNumber);
        int contentBudget = Math.max(150, maxChunkSize - prefix.length());

        String headerLine = tableLines.get(0);
        String separatorLine = tableLines.get(1);
        String tableHeaderBlock = headerLine + "\n" + separatorLine + "\n";

        List<String> dataRows = tableLines.subList(2, tableLines.size());
        if (dataRows.isEmpty()) {
            return emitChunk(segments, tableHeaderBlock.trim(), docTitle, currentH2, currentH3,
                    academicYear, department, pageNumber, baseMetadata, chunkSeq, true);
        }

        StringBuilder currentTableChunk = new StringBuilder(tableHeaderBlock);
        for (String row : dataRows) {
            String boundedRow = row.length() > contentBudget - tableHeaderBlock.length() - 2
                    ? row.substring(0, Math.max(40, contentBudget - tableHeaderBlock.length() - 2))
                    : row;
            if (currentTableChunk.length() + boundedRow.length() + 1 > contentBudget
                    && currentTableChunk.length() > tableHeaderBlock.length()) {
                chunkSeq = emitChunk(segments, currentTableChunk.toString().trim(), docTitle, currentH2, currentH3,
                        academicYear, department, pageNumber, baseMetadata, chunkSeq, true);
                currentTableChunk.setLength(0);
                currentTableChunk.append(tableHeaderBlock);
            }
            currentTableChunk.append(boundedRow).append("\n");
        }

        if (currentTableChunk.length() > tableHeaderBlock.length()) {
            chunkSeq = emitChunk(segments, currentTableChunk.toString().trim(), docTitle, currentH2, currentH3,
                    academicYear, department, pageNumber, baseMetadata, chunkSeq, true);
        }

        return chunkSeq;
    }

    private int emitProseWithBudget(List<TextSegment> segments,
                                    String content,
                                    String docTitle,
                                    String h2,
                                    String h3,
                                    String academicYear,
                                    String department,
                                    String pageNumber,
                                    Metadata baseMetadata,
                                    int chunkSeq) {
        if (content == null || content.isBlank()) return chunkSeq;

        String prefix = buildContextPrefix(docTitle, h2, h3, academicYear, department, pageNumber);
        int budget = Math.max(150, maxChunkSize - prefix.length());

        if (content.length() <= budget) {
            return emitChunk(segments, content, docTitle, h2, h3, academicYear, department, pageNumber,
                    baseMetadata, chunkSeq, false);
        }

        // Split oversized content at sentence/line/word boundaries with overlap
        int start = 0;
        while (start < content.length()) {
            int end = Math.min(content.length(), start + budget);
            if (end < content.length()) {
                int splitAt = findCleanSplitPoint(content, start, end);
                if (splitAt > start + 50) {
                    end = splitAt;
                }
            }
            String slice = content.substring(start, end).trim();
            if (!slice.isEmpty()) {
                chunkSeq = emitChunk(segments, slice, docTitle, h2, h3, academicYear, department, pageNumber,
                        baseMetadata, chunkSeq, false);
            }
            if (end >= content.length()) break;
            int nextStart = Math.max(start + 1, end - chunkOverlap);
            // Snap nextStart to a word boundary so we don't start mid-word
            while (nextStart < end && nextStart > 0 && !Character.isWhitespace(content.charAt(nextStart - 1))) {
                nextStart++;
            }
            if (nextStart >= end) nextStart = end;
            start = nextStart;
        }
        return chunkSeq;
    }

    private int findCleanSplitPoint(String text, int start, int maxEnd) {
        int nl = text.lastIndexOf('\n', maxEnd);
        if (nl > start + (maxEnd - start) / 2) return nl;

        for (int i = maxEnd - 1; i > start + (maxEnd - start) / 2; i--) {
            char c = text.charAt(i);
            if ((c == '.' || c == '!' || c == '?') && i + 1 < text.length() && Character.isWhitespace(text.charAt(i + 1))) {
                return i + 1;
            }
        }

        int space = text.lastIndexOf(' ', maxEnd);
        if (space > start + 50) return space;
        return maxEnd;
    }

    private String extractOverlapTail(String bufferText) {
        if (chunkOverlap <= 0 || bufferText.length() <= chunkOverlap) return "";
        int cut = bufferText.length() - chunkOverlap;
        int space = bufferText.indexOf(' ', cut);
        if (space >= 0 && space < bufferText.length() - 10) {
            return bufferText.substring(space + 1).trim();
        }
        return "";
    }

    private int emitChunk(List<TextSegment> segments,
                          String content,
                          String docTitle,
                          String h2,
                          String h3,
                          String academicYear,
                          String department,
                          String pageNumber,
                          Metadata baseMetadata,
                          int chunkSeq,
                          boolean isTable) {
        if (content.isBlank()) return chunkSeq;

        String breadcrumb = buildBreadcrumb(docTitle, h2, h3);
        String prefix = buildContextPrefix(docTitle, h2, h3, academicYear, department, pageNumber);
        String chunkText = prefix + content;

        Metadata meta = copyMetadata(baseMetadata);
        meta.put("title", docTitle);
        meta.put("breadcrumb", breadcrumb);
        if (!h2.isBlank()) meta.put("sectionHeading", h2);
        if (!h3.isBlank()) meta.put("subsectionHeading", h3);
        if (pageNumber != null) meta.put("pageNumber", pageNumber);
        meta.put("academicYear", academicYear);
        meta.put("department", department);
        meta.put("chunkIndex", String.valueOf(chunkSeq));
        meta.put("isTable", String.valueOf(isTable));

        segments.add(TextSegment.from(chunkText, meta));
        return chunkSeq + 1;
    }

    private String buildBreadcrumb(String docTitle, String h2, String h3) {
        StringBuilder breadcrumb = new StringBuilder(docTitle);
        if (h2 != null && !h2.isBlank()) breadcrumb.append(" > ").append(h2);
        if (h3 != null && !h3.isBlank() && !h3.equals(h2)) breadcrumb.append(" > ").append(h3);
        return breadcrumb.toString();
    }

    private String buildContextPrefix(String docTitle, String h2, String h3,
                                      String academicYear, String department, String pageNumber) {
        StringBuilder prefix = new StringBuilder();
        prefix.append("[").append(buildBreadcrumb(docTitle, h2, h3));
        if (pageNumber != null && !pageNumber.isBlank()) {
            prefix.append(" | Page ").append(pageNumber);
        }
        if (academicYear != null && !"General".equals(academicYear)) {
            prefix.append(" | AY: ").append(academicYear);
        }
        if (department != null && !"General".equals(department)) {
            prefix.append(" | Dept: ").append(department);
        }
        prefix.append("]\n");
        return prefix.toString();
    }

    private String resolveSectionYear(String docYear, String h2, String h3) {
        String heading = ((h2 != null ? h2 : "") + " " + (h3 != null ? h3 : "")).trim();
        if (!heading.isEmpty()) {
            Matcher m = AY_PATTERN.matcher(heading);
            if (m.find()) {
                String start = m.group(1);
                String end = m.group(2);
                if (end.length() == 4) end = end.substring(2);
                return start + "-" + end;
            }
        }
        return docYear != null ? docYear : "General";
    }

    private Metadata copyMetadata(Metadata source) {
        Metadata target = new Metadata();
        if (source != null) {
            source.toMap().forEach((k, v) -> {
                if (v != null) target.put(k, String.valueOf(v));
            });
        }
        return target;
    }

    private String getMetadataString(Metadata meta, String key, String defaultVal) {
        if (meta == null) return defaultVal;
        String val = meta.getString(key);
        return (val != null && !val.isBlank()) ? val : defaultVal;
    }
}
