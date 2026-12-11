package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.segment.TextSegment;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * In-memory Okapi BM25 lexical retrieval index with field-weighted metadata
 * indexing (title + section headings boosted alongside body text).
 */
@Component
public class BM25Index {

    private static final double K1 = 1.5;
    private static final double B  = 0.75;
    private static final int MAX_BM25_RESULTS = 80;
    private static final int MIN_TOKEN_LENGTH = 2;

    private static final Set<String> STOPWORDS = Set.of(
            "what", "which", "who", "whom", "when", "where", "why", "how",
            "is", "are", "was", "were", "be", "been", "do", "does", "did",
            "can", "could", "should", "would", "will", "shall", "may", "might",
            "the", "a", "an", "of", "to", "in", "on", "at", "for", "from", "by",
            "and", "or", "not", "no", "as", "with", "about", "into", "than",
            "this", "that", "these", "those", "there", "here", "it", "its",
            "i", "me", "my", "we", "our", "you", "your", "tell", "please",
            "have", "has", "had", "get", "give", "show", "find", "need", "want",
            "any", "much", "more", "some", "all", "also"
    );

    private volatile IndexSnapshot snapshot = IndexSnapshot.EMPTY;

    private record IndexSnapshot(
            List<TextSegment> documents,
            List<Map<String, Integer>> termFrequencies,
            List<Integer> docLengths,
            Map<String, Integer> documentFrequency,
            double avgDocLength,
            int numDocs
    ) {
        static final IndexSnapshot EMPTY = new IndexSnapshot(
                List.of(), List.of(), List.of(), Map.of(), 0.0, 0);
    }

    public void buildIndex(List<TextSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            snapshot = IndexSnapshot.EMPTY;
            return;
        }

        List<Map<String, Integer>> tfList = new ArrayList<>(segments.size());
        List<Integer> docLens = new ArrayList<>(segments.size());
        Map<String, Integer> df = new HashMap<>();
        long totalLength = 0;

        for (TextSegment seg : segments) {
            Map<String, Integer> tf = new HashMap<>();
            int docLen = 0;

            for (String t : tokenize(seg.text())) {
                tf.merge(t, 1, Integer::sum);
                docLen++;
            }

            // Boost title, sectionHeading, and department metadata tokens (2x weight)
            if (seg.metadata() != null) {
                String metaText = joinNonNull(
                        seg.metadata().getString("title"),
                        seg.metadata().getString("sectionHeading"),
                        seg.metadata().getString("subsectionHeading"),
                        seg.metadata().getString("department"),
                        seg.metadata().getString("category")
                );
                for (String t : tokenize(metaText)) {
                    tf.merge(t, 2, Integer::sum);
                    docLen += 2;
                }
            }

            totalLength += docLen;
            tfList.add(tf);
            docLens.add(docLen);

            for (String term : tf.keySet()) {
                df.merge(term, 1, Integer::sum);
            }
        }

        double avg = totalLength == 0 ? 1.0 : (double) totalLength / segments.size();
        snapshot = new IndexSnapshot(
                new ArrayList<>(segments),
                tfList,
                docLens,
                Collections.unmodifiableMap(df),
                avg,
                segments.size()
        );
    }

    public int size() {
        return snapshot.numDocs();
    }

    public List<BM25Result> search(String query) {
        IndexSnapshot idx = snapshot;
        if (idx.numDocs() == 0 || query == null || query.isBlank()) {
            return List.of();
        }

        List<String> queryTokens = tokenize(query);
        if (queryTokens.isEmpty()) return List.of();

        double[] scores = new double[idx.numDocs()];
        int N = idx.numDocs();

        for (String term : queryTokens) {
            Integer dfVal = idx.documentFrequency().get(term);
            if (dfVal == null) continue;

            double idf = Math.log((N - dfVal + 0.5) / (dfVal + 0.5) + 1.0);
            for (int i = 0; i < N; i++) {
                Integer tfVal = idx.termFrequencies().get(i).get(term);
                if (tfVal == null) continue;

                int docLen = idx.docLengths().get(i);
                double norm = 1.0 - B + B * (docLen / idx.avgDocLength());
                double tf = tfVal * (K1 + 1.0) / (tfVal + K1 * norm);
                scores[i] += idf * tf;
            }
        }

        List<BM25Result> results = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            if (scores[i] > 0.0) {
                results.add(new BM25Result(idx.documents().get(i), scores[i], i));
            }
        }
        results.sort(Comparator.comparingDouble(BM25Result::score).reversed());
        return results.subList(0, Math.min(MAX_BM25_RESULTS, results.size()));
    }

    /**
     * Tokenizes text while preserving compound identifiers (like {@code 2026-27} or {@code mht-cet})
     * as well as their alphanumeric parts.
     */
    public List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> tokens = new ArrayList<>();
        String lower = text.toLowerCase();

        // Split on whitespace/punctuation except hyphenated/dotted alphanumerics first to keep compounds
        for (String compound : lower.split("[\\s,;:|()\\[\\]{}\"'<>/?!]+")) {
            if (compound.isBlank()) continue;
            String cleanCompound = compound.replaceAll("^[^a-z0-9]+|[^a-z0-9]+$", "");
            if (cleanCompound.contains("-") || cleanCompound.contains(".")) {
                String compact = cleanCompound.replaceAll("[.-]", "");
                if (compact.length() >= MIN_TOKEN_LENGTH && !STOPWORDS.contains(compact)) {
                    tokens.add(compact);
                }
            }
            for (String raw : cleanCompound.split("[^a-z0-9]+")) {
                if (raw.length() < MIN_TOKEN_LENGTH || STOPWORDS.contains(raw)) continue;
                tokens.add(raw);
            }
        }
        return tokens;
    }

    private String joinNonNull(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p != null && !p.isBlank() && !"General".equals(p)) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(p);
            }
        }
        return sb.toString();
    }

    public record BM25Result(TextSegment segment, double score, int indexPos) {}
}
