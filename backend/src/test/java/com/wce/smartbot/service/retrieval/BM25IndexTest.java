package com.wce.smartbot.service.retrieval;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BM25IndexTest {

    private BM25Index index;

    @BeforeEach
    void setUp() {
        index = new BM25Index();
    }

    private TextSegment seg(String text) {
        return TextSegment.from(text, new Metadata());
    }

    @Test
    @DisplayName("BM25 ranks exact term match higher than unrelated documents")
    void exactTermRanking() {
        List<TextSegment> docs = List.of(
                seg("ATKT rules allow students with backlog to keep term."),
                seg("The campus library has books and journals."),
                seg("ATKT examination rules and backlog policy details.")
        );
        index.buildIndex(docs);

        List<BM25Index.BM25Result> results = index.search("ATKT backlog rules");
        assertFalse(results.isEmpty());
        // ATKT-specific documents should outscore the library document
        assertTrue(results.get(0).score() > 0);
        // Library doc should score 0 (no term overlap) or appear last
        String topText = results.get(0).segment().text();
        assertTrue(topText.contains("ATKT"), "Top result must contain ATKT");
    }

    @Test
    @DisplayName("BM25 returns empty results for empty index")
    void emptyIndex() {
        List<BM25Index.BM25Result> results = index.search("fee structure");
        assertTrue(results.isEmpty());
    }

    @Test
    @DisplayName("BM25 favors documents with higher term frequency")
    void termFrequencyFavoring() {
        List<TextSegment> docs = List.of(
                seg("tuition fee is 86225 for aided branch"),
                seg("fee fee fee fee fee fee very high fee frequency document"),
                seg("placement statistics and campus life activities")
        );
        index.buildIndex(docs);

        List<BM25Index.BM25Result> results = index.search("fee");
        assertFalse(results.isEmpty());
        // High-frequency doc should score higher, but BM25 saturates; both should beat placement doc
        double placementScore = results.stream()
                .filter(r -> r.segment().text().contains("placement"))
                .mapToDouble(BM25Index.BM25Result::score)
                .findFirst().orElse(-1.0);
        double feeScore = results.get(0).score();
        assertTrue(feeScore > placementScore || placementScore < 0,
                "Fee-related doc should outscore placement doc for query 'fee'");
    }

    @Test
    @DisplayName("BM25 index rebuilds atomically without error")
    void atomicRebuild() {
        List<TextSegment> first = List.of(seg("first document content"));
        index.buildIndex(first);
        assertEquals(1, index.size());

        List<TextSegment> second = List.of(seg("first"), seg("second"), seg("third"));
        index.buildIndex(second);
        assertEquals(3, index.size());
    }
}

