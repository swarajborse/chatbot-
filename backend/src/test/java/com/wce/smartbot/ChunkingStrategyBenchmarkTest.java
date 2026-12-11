package com.wce.smartbot;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wce.smartbot.service.chunking.SmartDocumentSplitter;
import com.wce.smartbot.service.metadata.MetadataEnricher;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChunkingStrategyBenchmarkTest {

    private EmbeddingModel embeddingModel;
    private MetadataEnricher metadataEnricher;
    private List<EvalQuestion> evalQuestions;
    private List<Document> corpusDocuments;

    @JsonIgnoreProperties(ignoreUnknown = true)
    record EvalQuestion(String id, String category, String question) {}

    record StrategyResult(
            String name,
            int totalChunks,
            int truncatedChunks,
            double hitAt1,
            double hitAt3,
            double hitAt5,
            double meanTopScore,
            long indexingTimeMs
    ) {}

    @BeforeAll
    void setup() throws Exception {
        embeddingModel = new AllMiniLmL6V2EmbeddingModel();
        metadataEnricher = new MetadataEnricher();

        try (InputStream in = getClass().getClassLoader().getResourceAsStream("eval-questions.json")) {
            evalQuestions = new ObjectMapper().readValue(in, new TypeReference<>() {});
        }
        corpusDocuments = loadCorpus();
    }

    @Test
    @DisplayName("Benchmark chunking strategies and verify zero oversized chunks in SmartDocumentSplitter")
    void runChunkingBenchmark() {
        DocumentSplitter splitterA = DocumentSplitters.recursive(1500, 200);
        StrategyResult resA = evaluateStrategy("Strategy A (Recursive 1500 - Baseline)", splitterA);

        DocumentSplitter splitterC = new SmartDocumentSplitter(800, 1000, 100);
        StrategyResult resC = evaluateStrategy("Strategy C (Smart Structure Splitter)", splitterC);

        assertEquals(0, resC.truncatedChunks(),
                "SmartDocumentSplitter must produce zero chunks exceeding 1000 chars");
        assertTrue(resC.meanTopScore() >= resA.meanTopScore() - 0.02,
                "SmartDocumentSplitter mean score should stay competitive with baseline");
    }

    private StrategyResult evaluateStrategy(String strategyName, DocumentSplitter splitter) {
        long start = System.currentTimeMillis();
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();

        int totalChunks = 0;
        int truncatedChunks = 0;

        for (Document doc : corpusDocuments) {
            List<TextSegment> segments = splitter.split(doc);
            for (TextSegment seg : segments) {
                totalChunks++;
                if (seg.text().length() > 1000) {
                    truncatedChunks++;
                }
                Embedding emb = embeddingModel.embed(seg).content();
                store.add(emb, seg);
            }
        }
        long indexTime = System.currentTimeMillis() - start;

        int hit1 = 0, hit3 = 0, hit5 = 0;
        double scoreSum = 0;
        double hitThreshold = 0.30;

        for (EvalQuestion q : evalQuestions) {
            Embedding queryEmb = embeddingModel.embed(q.question()).content();
            EmbeddingSearchResult<TextSegment> result = store.search(EmbeddingSearchRequest.builder()
                    .queryEmbedding(queryEmb)
                    .maxResults(5)
                    .minScore(0.0)
                    .build());

            List<EmbeddingMatch<TextSegment>> matches = result.matches();
            if (!matches.isEmpty()) {
                double top = matches.get(0).score();
                scoreSum += top;
                if (top >= hitThreshold) hit1++;
                if (matches.stream().limit(3).anyMatch(m -> m.score() >= hitThreshold)) hit3++;
                if (matches.stream().limit(5).anyMatch(m -> m.score() >= hitThreshold)) hit5++;
            }
        }

        int totalQuestions = evalQuestions.size();
        return new StrategyResult(
                strategyName, totalChunks, truncatedChunks,
                (double) hit1 / totalQuestions * 100.0,
                (double) hit3 / totalQuestions * 100.0,
                (double) hit5 / totalQuestions * 100.0,
                scoreSum / totalQuestions,
                indexTime
        );
    }

    private List<Document> loadCorpus() throws Exception {
        List<Document> docs = new ArrayList<>();
        Path cachePath = Path.of("data/page-cache.json");
        if (!Files.exists(cachePath)) {
            cachePath = Path.of("backend/data/page-cache.json");
        }

        if (Files.exists(cachePath)) {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Map<String, Object>> cacheData = mapper.readValue(
                    cachePath.toFile(), new TypeReference<>() {});

            for (Map.Entry<String, Map<String, Object>> entry : cacheData.entrySet()) {
                String url = entry.getKey();
                Map<String, Object> pageData = entry.getValue();
                String title = (String) pageData.get("title");
                String content = (String) pageData.get("content");
                if (content != null && content.length() > 50) {
                    Metadata m = new Metadata();
                    m.put("url", url);
                    m.put("title", title != null ? title : "WCE Page");
                    m.put("documentType", "HTML");
                    m.put("category", metadataEnricher.inferCategory(url, title));
                    m.put("department", metadataEnricher.inferDepartment(url, title));
                    m.put("academicYear", metadataEnricher.inferAcademicYear(title, content, url));
                    docs.add(Document.from(content, m));
                }
            }
        }
        return docs;
    }
}
