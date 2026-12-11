package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Reciprocal Rank Fusion (RRF) combiner for dense vector search and BM25 lexical search.
 *
 * <p>Uses calibrated exact-token matching (word/token set intersection instead of
 * substring containment) so exact-term bonuses enhance precision without overpowering
 * top dual-list RRF consensus.</p>
 */
@Component
public class ReciprocalRankFusion {

    private static final Logger log = LoggerFactory.getLogger(ReciprocalRankFusion.class);

    private static final int RRF_K = 60;
    private static final double EXACT_MATCH_BONUS = 0.015;

    public List<RankedResult> fuse(
            List<EmbeddingMatch<TextSegment>> denseMatches,
            List<BM25Index.BM25Result> bm25Results,
            List<String> queryTokens,
            int keepTopK) {

        Map<String, Double> rrfScores = new LinkedHashMap<>();
        Map<String, TextSegment> segmentMap = new LinkedHashMap<>();
        Map<String, Double> denseScores = new LinkedHashMap<>();
        Map<String, Double> bm25Scores = new LinkedHashMap<>();

        for (int rank = 0; rank < denseMatches.size(); rank++) {
            EmbeddingMatch<TextSegment> match = denseMatches.get(rank);
            String key = segmentKey(match.embedded());
            double contribution = 1.0 / (RRF_K + rank + 1);
            rrfScores.merge(key, contribution, Double::sum);
            segmentMap.putIfAbsent(key, match.embedded());
            denseScores.putIfAbsent(key, match.score());
        }

        for (int rank = 0; rank < bm25Results.size(); rank++) {
            BM25Index.BM25Result bm25 = bm25Results.get(rank);
            String key = segmentKey(bm25.segment());
            double contribution = 1.0 / (RRF_K + rank + 1);
            rrfScores.merge(key, contribution, Double::sum);
            segmentMap.putIfAbsent(key, bm25.segment());
            bm25Scores.putIfAbsent(key, bm25.score());
        }

        if (queryTokens != null && !queryTokens.isEmpty()) {
            Set<String> uniqueQueryTokens = new LinkedHashSet<>();
            for (String qt : queryTokens) {
                if (qt != null && qt.length() >= 3) uniqueQueryTokens.add(qt.toLowerCase());
            }
            if (!uniqueQueryTokens.isEmpty()) {
                for (Map.Entry<String, TextSegment> entry : segmentMap.entrySet()) {
                    Set<String> segTokens = tokenizeForExactMatch(entry.getValue().text());
                    long exactMatches = uniqueQueryTokens.stream()
                            .filter(segTokens::contains)
                            .count();
                    double bonus = EXACT_MATCH_BONUS * ((double) exactMatches / uniqueQueryTokens.size());
                    rrfScores.merge(entry.getKey(), bonus, Double::sum);
                }
            }
        }

        List<RankedResult> ranked = new ArrayList<>(rrfScores.size());
        for (Map.Entry<String, Double> e : rrfScores.entrySet()) {
            String key = e.getKey();
            ranked.add(new RankedResult(
                    segmentMap.get(key),
                    e.getValue(),
                    denseScores.getOrDefault(key, 0.0),
                    bm25Scores.getOrDefault(key, 0.0)
            ));
        }
        ranked.sort(Comparator.comparingDouble(RankedResult::rrfScore).reversed());

        List<RankedResult> result = ranked.subList(0, Math.min(keepTopK, ranked.size()));
        if (log.isDebugEnabled()) {
            log.debug("RRF fused {} dense + {} BM25 -> {} results (top RRF={})",
                    denseMatches.size(), bm25Results.size(), result.size(),
                    result.isEmpty() ? "0.0000" : String.format("%.4f", result.get(0).rrfScore()));
        }
        return result;
    }

    private Set<String> tokenizeForExactMatch(String text) {
        if (text == null || text.isBlank()) return Set.of();
        Set<String> tokens = new HashSet<>();
        for (String tok : text.toLowerCase().split("[^a-z0-9]+")) {
            if (tok.length() >= 3) tokens.add(tok);
        }
        return tokens;
    }

    private String segmentKey(TextSegment seg) {
        String url   = seg.metadata().getString("url");
        String chunk = seg.metadata().getString("chunkIndex");
        String page  = seg.metadata().getString("pageNumber");

        if (url != null && page != null && chunk != null) return url + "|p=" + page + "|c=" + chunk;
        if (url != null && chunk != null) return url + "|c=" + chunk;
        if (url != null && page != null)  return url + "|p=" + page;
        if (url != null)                   return url + "|t=" + seg.text().substring(0, Math.min(60, seg.text().length()));

        return "txt:" + seg.text().substring(0, Math.min(120, seg.text().length()));
    }

    public record RankedResult(
            TextSegment segment,
            double rrfScore,
            double denseScore,
            double bm25Score
    ) {
        public RankedResult(TextSegment segment, double rrfScore, double denseScore) {
            this(segment, rrfScore, denseScore, 0.0);
        }
    }
}
