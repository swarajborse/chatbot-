package com.wce.smartbot;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wce.smartbot.config.VectorStoreManager;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Retrieval Evaluation Harness for WCE SmartBot.
 *
 * <p>Loads 100 evaluation questions from {@code eval-questions.json} (5 categories,
 * 20 per category) and measures retrieval quality against the populated vector store.
 *
 * <h3>Metrics reported</h3>
 * <ul>
 *   <li><b>Hit@1</b> — fraction of questions where the top result has score ≥ threshold.</li>
 *   <li><b>Hit@3</b> — fraction of questions where at least one of the top-3 results
 *       has score ≥ threshold.</li>
 *   <li><b>Hit@5</b> — fraction of questions where at least one of the top-5 results
 *       has score ≥ threshold.</li>
 *   <li><b>Mean top-1 score</b> — average cosine-similarity of the best retrieved chunk.</li>
 * </ul>
 *
 * <p>The test skips automatically when:
 * <ul>
 *   <li>The vector store is empty (run {@code POST /api/ingest} first).</li>
 *   <li>The WCE website is unreachable (sandbox / offline mode).</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "app.vector-store.path=target/test-data/embeddings.json"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EvaluationTest {

    /** Minimum cosine-similarity score to count as a retrieval hit. */
    private static final double HIT_THRESHOLD = 0.25;

    /** Top-k values to evaluate. */
    private static final int[] K_VALUES = {1, 3, 5};

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    private VectorStoreManager vectorStoreManager;

    /* ─── DTO matching eval-questions.json ─────────────────────────────── */

    @JsonIgnoreProperties(ignoreUnknown = true)
    record EvalQuestion(String id, String category, String question) {}

    /* ─── Setup ─────────────────────────────────────────────────────────── */

    private List<EvalQuestion> questions;

    @BeforeAll
    void loadQuestions() throws Exception {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("eval-questions.json")) {
            questions = new ObjectMapper().readValue(
                    in, new TypeReference<List<EvalQuestion>>() {});
        }
        System.out.printf("Loaded %d evaluation questions%n", questions.size());
    }

    /* ─── Tests ─────────────────────────────────────────────────────────── */

    @Test
    void evaluateRetrievalQuality() {
        assumeTrue(isStorePopulated(),
                "Vector store is empty — run POST /api/ingest before evaluating.");
        assumeTrue(isSiteReachable(),
                "WCE website unreachable — skipping online-dependent evaluation.");

        // Per-category accumulators: category → [hitAtK counts per k-value, total, scoreSum]
        Map<String, int[]> categoryHits  = new LinkedHashMap<>();
        Map<String, int[]> categoryTotal = new LinkedHashMap<>();
        Map<String, double[]> categoryScoreSum = new LinkedHashMap<>();

        int[] globalHits     = new int[K_VALUES.length];
        double globalScoreSum = 0;
        int globalTotal       = 0;

        List<String> misses = new ArrayList<>();

        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("  WCE SmartBot — Retrieval Evaluation");
        System.out.println("════════════════════════════════════════════════════════════");

        for (EvalQuestion q : questions) {
            String cat = q.category();
            categoryHits.computeIfAbsent(cat, k -> new int[K_VALUES.length]);
            categoryTotal.computeIfAbsent(cat, k -> new int[K_VALUES.length]);
            categoryScoreSum.computeIfAbsent(cat, k -> new double[1]);

            Embedding queryEmbedding = embeddingModel.embed(q.question()).content();

            EmbeddingSearchResult<TextSegment> result = vectorStoreManager.getStore().search(
                    EmbeddingSearchRequest.builder()
                            .queryEmbedding(queryEmbedding)
                            .maxResults(K_VALUES[K_VALUES.length - 1]) // fetch max k
                            .minScore(0.0)
                            .build());

            List<EmbeddingMatch<TextSegment>> matches = new ArrayList<>(result.matches());
            matches.sort((a, b) -> Double.compare(b.score(), a.score()));

            double topScore = matches.isEmpty() ? 0.0 : matches.get(0).score();
            globalScoreSum += topScore;
            categoryScoreSum.get(cat)[0] += topScore;
            globalTotal++;

            boolean anyHit = false;
            for (int ki = 0; ki < K_VALUES.length; ki++) {
                int k = K_VALUES[ki];
                List<EmbeddingMatch<TextSegment>> topK = matches.subList(0, Math.min(k, matches.size()));
                boolean hit = false;
                for (EmbeddingMatch<TextSegment> m : topK) {
                    if (m.score() >= HIT_THRESHOLD) { hit = true; break; }
                }
                if (hit) {
                    globalHits[ki]++;
                    categoryHits.get(cat)[ki]++;
                }
                categoryTotal.get(cat)[ki]++;
                if (ki == 0 && hit) anyHit = true;
            }

            if (!anyHit) {
                misses.add(String.format("[%s] %s (top=%.3f)", q.id(), q.question(), topScore));
            }

            System.out.printf("  %s  %-12s  score=%.3f  %s%n",
                    topScore >= HIT_THRESHOLD ? "✓" : "✗",
                    q.id(),
                    topScore,
                    q.question().length() > 70
                            ? q.question().substring(0, 67) + "..."
                            : q.question());
        }

        // ── Per-category summary ─────────────────────────────────────────
        System.out.println("\n────────────────────────────────────────────────────────────");
        System.out.printf("  %-16s  %s%n", "Category", "Hit@1  Hit@3  Hit@5  AvgScore");
        System.out.println("  ────────────────  ────────────────────────────────────");
        for (String cat : categoryHits.keySet()) {
            int[] hits  = categoryHits.get(cat);
            int[] total = categoryTotal.get(cat);
            double avgScore = categoryScoreSum.get(cat)[0] / total[0];
            System.out.printf("  %-16s  %4.0f%%  %4.0f%%  %4.0f%%  %.3f%n",
                    cat,
                    100.0 * hits[0] / total[0],
                    100.0 * hits[1] / total[1],
                    100.0 * hits[2] / total[2],
                    avgScore);
        }

        // ── Global summary ───────────────────────────────────────────────
        System.out.println("  ────────────────  ────────────────────────────────────");
        System.out.printf("  %-16s  %4.0f%%  %4.0f%%  %4.0f%%  %.3f%n",
                "OVERALL",
                100.0 * globalHits[0] / globalTotal,
                100.0 * globalHits[1] / globalTotal,
                100.0 * globalHits[2] / globalTotal,
                globalScoreSum / globalTotal);

        if (!misses.isEmpty()) {
            System.out.println("\n  Questions with no hit@1:");
            misses.forEach(m -> System.out.println("    ✗ " + m));
        }
        System.out.println("════════════════════════════════════════════════════════════\n");

        // ── Assertions ───────────────────────────────────────────────────
        double hit5Rate = (double) globalHits[2] / globalTotal;
        assertTrue(hit5Rate >= 0.70,
                String.format("Hit@5 rate %.1f%% is below 70%% — retrieval quality needs improvement.",
                        hit5Rate * 100));

        double meanTopScore = globalScoreSum / globalTotal;
        assertTrue(meanTopScore >= 0.25,
                String.format("Mean top-1 score %.3f is below 0.25 — embeddings may not be aligned.",
                        meanTopScore));
    }

    /* ─── Helpers ───────────────────────────────────────────────────────── */

    private boolean isStorePopulated() {
        try {
            Embedding probe = embeddingModel.embed("test").content();
            EmbeddingSearchResult<TextSegment> r = vectorStoreManager.getStore().search(
                    EmbeddingSearchRequest.builder()
                            .queryEmbedding(probe)
                            .maxResults(1)
                            .minScore(0.0)
                            .build());
            return !r.matches().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isSiteReachable() {
        try {
            return Jsoup.connect("https://walchandsangli.ac.in/")
                    .userAgent("WCE-SmartBot-Test")
                    .timeout(8_000)
                    .execute()
                    .statusCode() < 400;
        } catch (Exception e) {
            return false;
        }
    }
}
