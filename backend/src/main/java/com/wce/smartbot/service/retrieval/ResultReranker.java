package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.segment.TextSegment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Stage-2 multi-signal reranker and context-noise filter.
 *
 * <p>Operates over the top RRF candidates before LLM generation to:</p>
 * <ul>
 *   <li>Combine normalized RRF score, dense cosine similarity, metadata alignment
 *       (academic year, department, category), and title/section lexical match.</li>
 *   <li>Slightly favor newer academic years when no older year is specified.</li>
 *   <li>Enforce per-URL chunk diversity so one multi-section page cannot crowd out
 *       other relevant pages.</li>
 *   <li>Prune low-relevance tail chunks so irrelevant context does not enter the LLM prompt.</li>
 * </ul>
 */
@Component
public class ResultReranker {

    private static final Logger log = LoggerFactory.getLogger(ResultReranker.class);

    @Value("${app.rag.max-chunks-per-source:3}")
    private int maxChunksPerSource = 3;

    public List<ReciprocalRankFusion.RankedResult> rerank(
            List<ReciprocalRankFusion.RankedResult> candidates,
            MetadataFilter.QuerySignals signals,
            List<String> coreQueryTokens,
            int keepTopK) {

        if (candidates == null || candidates.isEmpty() || keepTopK <= 0) {
            return List.of();
        }

        double maxRrf = candidates.stream()
                .mapToDouble(ReciprocalRankFusion.RankedResult::rrfScore)
                .max().orElse(1.0);
        if (maxRrf <= 0.0) maxRrf = 1.0;

        Set<String> coreTokenSet = new LinkedHashSet<>();
        if (coreQueryTokens != null) {
            for (String t : coreQueryTokens) {
                if (t != null && t.length() >= 3) coreTokenSet.add(t.toLowerCase());
            }
        }

        List<ScoredCandidate> scored = new ArrayList<>(candidates.size());
        for (ReciprocalRankFusion.RankedResult cand : candidates) {
            double rrfNorm = cand.rrfScore() / maxRrf;
            double dense = Math.max(0.0, cand.denseScore());
            TextSegment seg = cand.segment();

            double metaBoost = computeMetadataBoost(seg, signals);
            double titleBoost = computeTitleHeadingOverlap(seg, coreTokenSet);
            double recencyBoost = computeRecencyTieBreaker(seg, signals);

            double composite = (0.48 * rrfNorm) + (0.32 * dense) + metaBoost + titleBoost + recencyBoost;
            scored.add(new ScoredCandidate(cand, composite));
        }

        scored.sort(Comparator.comparingDouble(ScoredCandidate::compositeScore).reversed());

        double topComposite = scored.get(0).compositeScore();
        double minAcceptableScore = topComposite * 0.42;

        List<ReciprocalRankFusion.RankedResult> selected = new ArrayList<>();
        List<ReciprocalRankFusion.RankedResult> overflow = new ArrayList<>();
        Map<String, Integer> perUrlCount = new HashMap<>();

        for (ScoredCandidate sc : scored) {
            ReciprocalRankFusion.RankedResult cand = sc.result();
            // Prune noisy irrelevant tail chunks
            if (!selected.isEmpty() && sc.compositeScore() < minAcceptableScore
                    && cand.denseScore() < 0.30 && cand.bm25Score() <= 0.0) {
                continue;
            }

            String url = cand.segment().metadata().getString("url");
            String urlKey = url != null ? url : "__no_url__";
            int count = perUrlCount.getOrDefault(urlKey, 0);

            if (count < maxChunksPerSource) {
                selected.add(cand);
                perUrlCount.put(urlKey, count + 1);
                if (selected.size() >= keepTopK) break;
            } else {
                overflow.add(cand);
            }
        }

        // Fill remaining slots from overflow only if still reasonably relevant
        for (ReciprocalRankFusion.RankedResult cand : overflow) {
            if (selected.size() >= keepTopK) break;
            if (cand.denseScore() >= 0.45 || cand.bm25Score() > 0.0) {
                selected.add(cand);
            }
        }

        log.debug("Reranker: {} candidates -> {} selected (top composite={})",
                candidates.size(), selected.size(), String.format("%.3f", topComposite));
        return selected;
    }

    private double computeMetadataBoost(TextSegment seg, MetadataFilter.QuerySignals signals) {
        if (signals == null || seg.metadata() == null) return 0.0;
        double boost = 0.0;

        if (signals.academicYear().isPresent()) {
            String ay = seg.metadata().getString("academicYear");
            if (signals.academicYear().get().equals(ay)) boost += 0.12;
        }
        if (signals.department().isPresent()) {
            String dept = seg.metadata().getString("department");
            if (signals.department().get().equals(dept)) boost += 0.12;
        }
        if (signals.category().isPresent()) {
            String cat = seg.metadata().getString("category");
            if (signals.category().get().equalsIgnoreCase(cat)) boost += 0.08;
        }
        return boost;
    }

    private double computeTitleHeadingOverlap(TextSegment seg, Set<String> coreTokens) {
        if (coreTokens.isEmpty() || seg.metadata() == null) return 0.0;
        String header = (nonNull(seg.metadata().getString("title")) + " "
                + nonNull(seg.metadata().getString("sectionHeading")) + " "
                + nonNull(seg.metadata().getString("url"))).toLowerCase();
        long matches = coreTokens.stream().filter(header::contains).count();
        return 0.12 * ((double) matches / coreTokens.size());
    }

    private double computeRecencyTieBreaker(TextSegment seg, MetadataFilter.QuerySignals signals) {
        if (signals != null && signals.academicYear().isPresent()) return 0.0;
        if (seg.metadata() == null) return 0.0;
        String ay = seg.metadata().getString("academicYear");
        if (ay == null || "General".equals(ay)) return 0.0;
        try {
            int startYear = Integer.parseInt(ay.substring(0, 4));
            return Math.max(0.0, (startYear - 2020) * 0.005);
        } catch (Exception e) {
            return 0.0;
        }
    }

    private String nonNull(String s) {
        return s != null ? s : "";
    }

    private record ScoredCandidate(ReciprocalRankFusion.RankedResult result, double compositeScore) {}
}
