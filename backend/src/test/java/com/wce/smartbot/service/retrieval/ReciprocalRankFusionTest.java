package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReciprocalRankFusionTest {

    private ReciprocalRankFusion rrf;

    @BeforeEach
    void setUp() {
        rrf = new ReciprocalRankFusion();
    }

    private static TextSegment seg(String url, String chunkIdx, String text) {
        Metadata meta = new Metadata();
        meta.put("url", url);
        meta.put("chunkIndex", chunkIdx);
        return TextSegment.from(text, meta);
    }

    private static EmbeddingMatch<TextSegment> denseMatch(TextSegment seg, double score) {
        return new EmbeddingMatch<>(score, "id", Embedding.from(new float[]{0f}), seg);
    }

    private static int bm25Counter = 0;

    private static BM25Index.BM25Result bm25Result(TextSegment seg, double score) {
        return new BM25Index.BM25Result(seg, score, bm25Counter++);
    }

    // ── Core fusion logic ────────────────────────────────────────────────────

    @Test
    @DisplayName("Segment in BOTH lists scores higher than segment in only one list")
    void fusion_bothListsHigherThanOne() {
        TextSegment shared = seg("https://wce.ac.in/fees", "0", "fee structure for all branches");
        TextSegment denseOnly = seg("https://wce.ac.in/hostel", "1", "hostel accommodation");
        TextSegment bm25Only = seg("https://wce.ac.in/exam", "2", "exam schedule");

        List<EmbeddingMatch<TextSegment>> dense = List.of(
                denseMatch(shared, 0.9),
                denseMatch(denseOnly, 0.7)
        );
        List<BM25Index.BM25Result> bm25 = List.of(
                bm25Result(shared, 15.0),
                bm25Result(bm25Only, 10.0)
        );

        List<ReciprocalRankFusion.RankedResult> result =
                rrf.fuse(dense, bm25, List.of("fee", "structure"), 10);

        assertThat(result).isNotEmpty();
        // "shared" should rank first because it appears in both lists
        TextSegment topSeg = result.get(0).segment();
        assertThat(topSeg.metadata().getString("url")).isEqualTo("https://wce.ac.in/fees");
    }

    @Test
    @DisplayName("Top-k limit is respected")
    void fusion_topKRespected() {
        List<EmbeddingMatch<TextSegment>> dense = List.of(
                denseMatch(seg("https://wce.ac.in/a", "0", "text a"), 0.9),
                denseMatch(seg("https://wce.ac.in/b", "1", "text b"), 0.8),
                denseMatch(seg("https://wce.ac.in/c", "2", "text c"), 0.7),
                denseMatch(seg("https://wce.ac.in/d", "3", "text d"), 0.6)
        );

        List<ReciprocalRankFusion.RankedResult> result =
                rrf.fuse(dense, List.of(), List.of("text"), 2);

        assertThat(result).hasSize(2);
    }

    @Test
    @DisplayName("Empty dense and BM25 lists return empty result")
    void fusion_emptyLists() {
        List<ReciprocalRankFusion.RankedResult> result =
                rrf.fuse(List.of(), List.of(), List.of(), 10);
        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Exact keyword bonus applied when query tokens found verbatim in segment")
    void fusion_exactKeywordBonus() {
        // Two segments, both ranked equally by dense alone (rank 0 and 1)
        // segA contains ALL query tokens exactly → should get bonus
        TextSegment segA = seg("https://wce.ac.in/fees", "0",
                "atkt rules backlog allowed keep term second year");
        TextSegment segB = seg("https://wce.ac.in/exam", "1",
                "general examination policy for all students");

        List<EmbeddingMatch<TextSegment>> dense = List.of(
                denseMatch(segA, 0.70),
                denseMatch(segB, 0.75)  // segB ranked higher by dense alone
        );

        // No BM25 — isolate the exact keyword bonus effect
        List<ReciprocalRankFusion.RankedResult> result =
                rrf.fuse(dense, List.of(),
                        List.of("atkt", "backlog", "allowed", "keep", "term"),
                        10);

        // segA has all 5 tokens verbatim → higher total RRF + bonus
        // segB has 0 tokens verbatim → lower total
        assertThat(result).isNotEmpty();
        // segA should beat segB despite being ranked lower in dense
        assertThat(result.get(0).segment().metadata().getString("url"))
                .isEqualTo("https://wce.ac.in/fees");
    }

    @Test
    @DisplayName("Results are sorted in descending RRF score order")
    void fusion_descendingOrder() {
        List<EmbeddingMatch<TextSegment>> dense = List.of(
                denseMatch(seg("https://wce.ac.in/a", "0", "text a"), 0.9),
                denseMatch(seg("https://wce.ac.in/b", "1", "text b"), 0.5)
        );

        List<ReciprocalRankFusion.RankedResult> result =
                rrf.fuse(dense, List.of(), List.of(), 10);

        for (int i = 0; i < result.size() - 1; i++) {
            assertThat(result.get(i).rrfScore())
                    .isGreaterThanOrEqualTo(result.get(i + 1).rrfScore());
        }
    }

    @Test
    @DisplayName("Dense-only result: single list produces valid ranking")
    void fusion_denseOnly() {
        List<EmbeddingMatch<TextSegment>> dense = List.of(
                denseMatch(seg("https://wce.ac.in/fees", "0", "fee structure"), 0.85)
        );
        List<ReciprocalRankFusion.RankedResult> result =
                rrf.fuse(dense, List.of(), List.of("fee"), 5);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).rrfScore()).isGreaterThan(0.0);
    }

    @Test
    @DisplayName("BM25-only result: single list produces valid ranking")
    void fusion_bm25Only() {
        List<BM25Index.BM25Result> bm25 = List.of(
                bm25Result(seg("https://wce.ac.in/hostel", "0", "hostel accommodation"), 12.5)
        );
        List<ReciprocalRankFusion.RankedResult> result =
                rrf.fuse(List.of(), bm25, List.of("hostel"), 5);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).rrfScore()).isGreaterThan(0.0);
    }
}
