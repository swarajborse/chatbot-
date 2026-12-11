package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ResultRerankerTest {

    private ResultReranker reranker;

    @BeforeEach
    void setUp() {
        reranker = new ResultReranker();
    }

    private ReciprocalRankFusion.RankedResult candidate(
            String url, String title, String ay, String dept, double rrf, double dense, double bm25, String text) {
        Metadata m = new Metadata();
        m.put("url", url);
        m.put("title", title);
        m.put("academicYear", ay);
        m.put("department", dept);
        return new ReciprocalRankFusion.RankedResult(TextSegment.from(text, m), rrf, dense, bm25);
    }

    @Test
    @DisplayName("Caps chunks per single URL to ensure source diversity")
    void rerank_enforcesPerUrlDiversityCap() {
        List<ReciprocalRankFusion.RankedResult> candidates = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            candidates.add(candidate("https://walchandsangli.ac.in/home", "Home", "General", "General",
                    0.030 - i * 0.001, 0.80 - i * 0.02, 5.0, "Home content " + i));
        }
        candidates.add(candidate("https://walchandsangli.ac.in/admissions/", "Admissions", "General", "General",
                0.022, 0.72, 4.0, "Admissions process details"));

        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.empty(), Optional.empty(), Optional.empty());

        List<ReciprocalRankFusion.RankedResult> result = reranker.rerank(
                candidates, signals, List.of("admissions"), 4);

        long homeCount = result.stream()
                .filter(r -> "https://walchandsangli.ac.in/home".equals(r.segment().metadata().getString("url")))
                .count();
        assertThat(homeCount).isLessThanOrEqualTo(3);
        assertThat(result).anyMatch(r -> r.segment().metadata().getString("url").contains("/admissions/"));
    }

    @Test
    @DisplayName("Prunes low-relevance noisy tail chunks")
    void rerank_prunesLowRelevanceNoise() {
        List<ReciprocalRankFusion.RankedResult> candidates = List.of(
                candidate("https://walchandsangli.ac.in/fees", "Fee Structure 2026-27", "2026-27", "General",
                        0.032, 0.85, 8.0, "FY BTech Fee Structure 2026-27"),
                candidate("https://walchandsangli.ac.in/noise", "Unrelated", "General", "General",
                        0.005, 0.22, 0.0, "Unrelated footer note")
        );

        MetadataFilter.QuerySignals signals = new MetadataFilter.QuerySignals(
                Optional.of("2026-27"), Optional.empty(), Optional.of("Fees"));

        List<ReciprocalRankFusion.RankedResult> result = reranker.rerank(
                candidates, signals, List.of("fee", "2026"), 5);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).segment().metadata().getString("url")).contains("/fees");
    }
}
