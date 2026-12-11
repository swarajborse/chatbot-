package com.wce.smartbot.service.validation;

import com.wce.smartbot.dto.SourceInfo;
import com.wce.smartbot.service.retrieval.ReciprocalRankFusion;
import dev.langchain4j.data.segment.TextSegment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Citation verification and factual grounding validation layer.
 *
 * <p>Validates cited {@code [Source N]} tags against retrieved evidence, strips
 * out-of-bounds or ungrounded citations, prevents attaching sources to refusals/clarifications,
 * and builds a deduplicated, verified {@link SourceInfo} list.</p>
 */
@Component
public class CitationValidator {

    private static final Logger log = LoggerFactory.getLogger(CitationValidator.class);

    private static final Pattern CITATION_PATTERN = Pattern.compile(
            "\\[Source\\s*(\\d+)(?:,\\s*Page\\s*(\\d+))?\\]",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> STOPWORDS = Set.of(
            "the", "and", "for", "with", "from", "that", "this", "these", "those",
            "have", "has", "had", "will", "shall", "would", "should", "could",
            "college", "sangli", "walchand", "engineering", "student", "students",
            "about", "which", "there", "their", "they", "been", "also", "into",
            "more", "official", "website", "available", "offers", "offered", "provides"
    );

    public record ValidationResult(
            String sanitizedAnswer,
            List<SourceInfo> verifiedSources,
            int totalCitationsFound,
            int invalidCitationsRemoved
    ) {}

    public ValidationResult validate(
            String answer,
            List<ReciprocalRankFusion.RankedResult> fusedResults) {

        if (answer == null || answer.isBlank()) {
            return new ValidationResult(answer, List.of(), 0, 0);
        }

        String normalizedAnswer = answer
                .replaceAll("(?i)\\[Source\\s*(\\d+)\\s*,\\s*(?:Source\\s*)?(\\d+)\\]", "[Source $1] [Source $2]")
                .replaceAll("(?i)\\[Source\\s*(\\d+)\\s*,\\s*(?:Source\\s*)?(\\d+)\\s*,\\s*(?:Source\\s*)?(\\d+)\\]", "[Source $1] [Source $2] [Source $3]");

        if (fusedResults == null || fusedResults.isEmpty()) {
            String cleaned = CITATION_PATTERN.matcher(normalizedAnswer).replaceAll("").replaceAll(" +", " ").trim();
            return new ValidationResult(cleaned, List.of(), 0, 0);
        }

        int maxValidSourceIndex = fusedResults.size();
        Set<Integer> validCitedIndices = new LinkedHashSet<>();
        int totalFound = 0;
        int invalidRemoved = 0;

        StringBuilder sanitized = new StringBuilder();
        Matcher matcher = CITATION_PATTERN.matcher(normalizedAnswer);
        int lastEnd = 0;

        while (matcher.find()) {
            totalFound++;
            int sourceIndex;
            try {
                sourceIndex = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException e) {
                sourceIndex = -1;
            }

            String pageStr = matcher.group(2);
            Integer claimedPage = pageStr != null ? Integer.parseInt(pageStr) : null;

            if (sourceIndex >= 1 && sourceIndex <= maxValidSourceIndex) {
                TextSegment seg = fusedResults.get(sourceIndex - 1).segment();
                String segPageStr = seg.metadata().getString("pageNumber");
                Integer actualPage = null;
                try {
                    if (segPageStr != null) actualPage = Integer.parseInt(segPageStr);
                } catch (NumberFormatException ignored) {}

                String sentencePrefix = extractSentencePrefix(normalizedAnswer, matcher.start());
                boolean isGrounded = verifyGrounding(sentencePrefix, seg);

                if (isGrounded) {
                    validCitedIndices.add(sourceIndex);
                    sanitized.append(normalizedAnswer, lastEnd, matcher.start());

                    if (actualPage != null) {
                        sanitized.append(String.format("[Source %d, Page %d]", sourceIndex, actualPage));
                    } else if (claimedPage != null) {
                        sanitized.append(String.format("[Source %d, Page %d]", sourceIndex, claimedPage));
                    } else {
                        sanitized.append(String.format("[Source %d]", sourceIndex));
                    }
                } else {
                    log.warn("Dropped ungrounded citation [Source {}] for sentence: '{}'", sourceIndex, sentencePrefix);
                    invalidRemoved++;
                    sanitized.append(normalizedAnswer, lastEnd, matcher.start());
                }
            } else {
                log.warn("Removed out-of-bounds citation [Source {}] (valid range: 1..{})",
                        sourceIndex, maxValidSourceIndex);
                invalidRemoved++;
                sanitized.append(normalizedAnswer, lastEnd, matcher.start());
            }

            lastEnd = matcher.end();
        }

        sanitized.append(normalizedAnswer.substring(lastEnd));

        List<SourceInfo> verifiedSources = new ArrayList<>();
        Map<String, SourceInfo> seenUrls = new LinkedHashMap<>();

        if (!isRefusalOrClarification(answer)) {
            if (!validCitedIndices.isEmpty()) {
                for (int idx : validCitedIndices) {
                    addSourceInfo(seenUrls, fusedResults.get(idx - 1));
                }
            } else {
                int limit = Math.min(3, fusedResults.size());
                for (int i = 0; i < limit; i++) {
                    addSourceInfo(seenUrls, fusedResults.get(i));
                }
            }
        }

        verifiedSources.addAll(seenUrls.values());

        return new ValidationResult(
                sanitized.toString().replaceAll(" +", " ").trim(),
                verifiedSources,
                totalFound,
                invalidRemoved
        );
    }

    private void addSourceInfo(Map<String, SourceInfo> seenUrls, ReciprocalRankFusion.RankedResult r) {
        TextSegment seg = r.segment();
        String url = seg.metadata().getString("url");
        if (url == null || seenUrls.containsKey(url)) return;

        String title   = seg.metadata().getString("title");
        String docType = seg.metadata().getString("documentType");
        String pageStr = seg.metadata().getString("pageNumber");
        Integer pageNum = null;
        try {
            if (pageStr != null) pageNum = Integer.parseInt(pageStr);
        } catch (NumberFormatException ignored) {}

        seenUrls.put(url, new SourceInfo(
                title != null ? title : "WCE Official Page",
                url,
                Math.round(r.denseScore() * 1000.0) / 1000.0,
                docType != null ? docType : "HTML",
                pageNum
        ));
    }

    private boolean verifyGrounding(String sentence, TextSegment seg) {
        if (sentence == null || sentence.isBlank()) return true;

        StringBuilder corpus = new StringBuilder(seg.text().toLowerCase());
        if (seg.metadata() != null) {
            String title = seg.metadata().getString("title");
            String sec = seg.metadata().getString("sectionHeading");
            if (title != null) corpus.append(" ").append(title.toLowerCase());
            if (sec != null) corpus.append(" ").append(sec.toLowerCase());
        }
        String chunkLower = corpus.toString();

        String[] tokens = sentence.toLowerCase().split("[^a-z0-9]+");
        int contentWordCount = 0;
        int matchingWords = 0;

        for (String t : tokens) {
            if (t.length() >= 4 && !STOPWORDS.contains(t)) {
                contentWordCount++;
                String stem = simpleStem(t);
                if (chunkLower.contains(t) || (stem.length() >= 4 && chunkLower.contains(stem))) {
                    matchingWords++;
                }
            }
        }

        if (contentWordCount > 0) {
            return matchingWords > 0;
        }
        return true;
    }

    private String simpleStem(String w) {
        if (w.endsWith("ing") && w.length() > 6) return w.substring(0, w.length() - 3);
        if (w.endsWith("ed") && w.length() > 5) return w.substring(0, w.length() - 2);
        if (w.endsWith("s") && w.length() > 4) return w.substring(0, w.length() - 1);
        return w;
    }

    private String extractSentencePrefix(String text, int citationStart) {
        int start = Math.max(0, citationStart - 160);
        String sub = text.substring(start, citationStart);
        int lastPeriod = Math.max(sub.lastIndexOf('.'), Math.max(sub.lastIndexOf('\n'), sub.lastIndexOf(';')));
        if (lastPeriod >= 0 && lastPeriod < sub.length() - 1) {
            return sub.substring(lastPeriod + 1).trim();
        }
        return sub.trim();
    }

    private boolean isRefusalOrClarification(String text) {
        String lower = text.toLowerCase();
        return lower.contains("couldn't find")
                || lower.contains("could not be found on the official wce website")
                || lower.contains("not available on the official wce website")
                || lower.contains("not available in official")
                || lower.contains("i don't have verified")
                || lower.contains("could you please clarify")
                || lower.contains("could you please specify")
                || lower.contains("please contact wce directly");
    }
}
