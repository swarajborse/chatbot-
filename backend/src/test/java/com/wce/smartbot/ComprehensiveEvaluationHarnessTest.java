package com.wce.smartbot;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wce.smartbot.config.VectorStoreManager;
import com.wce.smartbot.dto.ChatResponse;
import com.wce.smartbot.service.ChatService;
import com.wce.smartbot.service.chunking.SmartDocumentSplitter;
import com.wce.smartbot.service.metadata.MetadataEnricher;
import com.wce.smartbot.service.retrieval.BM25Index;
import com.wce.smartbot.service.retrieval.MetadataFilter;
import com.wce.smartbot.service.retrieval.QueryRewriter;
import com.wce.smartbot.service.retrieval.ReciprocalRankFusion;
import com.wce.smartbot.service.retrieval.ResultReranker;
import com.wce.smartbot.service.validation.AbstentionEngine;
import com.wce.smartbot.service.validation.CitationValidator;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Evaluation harness exercising the hybrid RAG pipeline strictly over scraped
 * WCE website pages (without manual FAQ files).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ComprehensiveEvaluationHarnessTest {

    private EmbeddingModel embeddingModel;
    private MetadataEnricher metadataEnricher;
    private VectorStoreManager vectorStoreManager;
    private BM25Index bm25Index;
    private QueryRewriter queryRewriter;
    private MetadataFilter metadataFilter;
    private ReciprocalRankFusion rrFusion;
    private ResultReranker resultReranker;
    private AbstentionEngine abstentionEngine;
    private CitationValidator citationValidator;
    private ChatService chatService;

    private List<EvalQuestion> evalQuestions;

    @JsonIgnoreProperties(ignoreUnknown = true)
    record EvalQuestion(
            String id,
            String category,
            String testType,
            String question,
            boolean expectedAbstention,
            boolean expectedClarification,
            List<String> expectedKeywords
    ) {}

    static class MockModel implements ChatLanguageModel {
        @Override
        public String generate(String userMessage) {
            return "Based on official WCE website records, the information is verified [Source 1].";
        }

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            return Response.from(AiMessage.from("Based on official WCE website records, the information is verified [Source 1]."));
        }
    }

    @BeforeAll
    void setup() throws Exception {
        embeddingModel = new AllMiniLmL6V2EmbeddingModel();
        metadataEnricher = new MetadataEnricher();
        bm25Index = new BM25Index();

        try (InputStream in = getClass().getClassLoader().getResourceAsStream("eval-questions.json")) {
            evalQuestions = new ObjectMapper().readValue(in, new TypeReference<>() {});
        }

        List<Document> corpusDocs = loadCorpus();

        SmartDocumentSplitter splitter = new SmartDocumentSplitter(800, 1000, 100);
        List<TextSegment> allSegments = new ArrayList<>();
        for (Document d : corpusDocs) {
            allSegments.addAll(splitter.split(d));
        }

        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        for (TextSegment seg : allSegments) {
            store.add(embeddingModel.embed(seg.text()).content(), seg);
        }

        Path testStorePath = Path.of("target/eval-store/embeddings.json");
        Files.deleteIfExists(testStorePath);
        vectorStoreManager = new VectorStoreManager(testStorePath.toString(), bm25Index);
        vectorStoreManager.replaceStore(store);

        queryRewriter = new QueryRewriter();
        metadataFilter = new MetadataFilter();
        rrFusion = new ReciprocalRankFusion();
        resultReranker = new ResultReranker();
        abstentionEngine = new AbstentionEngine();
        citationValidator = new CitationValidator();

        chatService = new ChatService(
                new MockModel(),
                embeddingModel,
                vectorStoreManager,
                queryRewriter,
                metadataFilter,
                rrFusion,
                resultReranker,
                abstentionEngine,
                citationValidator
        );
    }

    @Test
    @DisplayName("Run comprehensive evaluation suite against scraped website corpus")
    void evaluateFullSystem() {
        int totalStandard = 0;
        int hit1 = 0, hit3 = 0, hit5 = 0;
        double mrrSum = 0.0;

        int totalUnanswerable = 0;
        int correctAbstentions = 0;

        int totalAmbiguous = 0;
        int correctClarifications = 0;

        int totalIncorrectRefusals = 0;

        for (EvalQuestion q : evalQuestions) {
            ChatResponse response = chatService.chat(q.question(), List.of());
            String answer = response.answer();

            boolean isRefusal = answer.contains("couldn't find")
                    || answer.contains("could not be found")
                    || answer.contains("don't have verified")
                    || answer.contains("Career Development Cell")
                    || answer.contains("Fees Regulating Authority")
                    || answer.contains("Hostel Rector")
                    || answer.contains("Examination Cell")
                    || answer.contains("Scholarship Section")
                    || answer.contains("info@walchandsangli.ac.in");

            boolean isClarification = answer.contains("clarify") || answer.contains("specify")
                    || answer.contains("please share");

            if ("unanswerable".equalsIgnoreCase(q.testType()) || q.expectedAbstention()) {
                totalUnanswerable++;
                if (isRefusal) correctAbstentions++;
            } else if ("ambiguous".equalsIgnoreCase(q.testType()) || q.expectedClarification()) {
                totalAmbiguous++;
                if (isClarification) correctClarifications++;
            } else {
                totalStandard++;
                if (isRefusal) totalIncorrectRefusals++;

                int rank = evaluateRetrievalRank(q);
                if (rank == 1) {
                    hit1++; hit3++; hit5++;
                    mrrSum += 1.0;
                } else if (rank == 2 || rank == 3) {
                    hit3++; hit5++;
                    mrrSum += 1.0 / rank;
                } else if (rank == 4 || rank == 5) {
                    hit5++;
                    mrrSum += 1.0 / rank;
                } else if (rank > 0) {
                    mrrSum += 1.0 / rank;
                }
            }
        }

        double hit5Rate = totalStandard > 0 ? (double) hit5 / totalStandard * 100.0 : 0.0;
        double abstentionRate = totalUnanswerable > 0 ? (double) correctAbstentions / totalUnanswerable * 100.0 : 100.0;
        double clarificationRate = totalAmbiguous > 0 ? (double) correctClarifications / totalAmbiguous * 100.0 : 100.0;

        System.out.printf("Eval summary: Hit@5=%.1f%%, Abstention=%.1f%%, Clarification=%.1f%%, IncorrectRefusals=%d/%d%n",
                hit5Rate, abstentionRate, clarificationRate, totalIncorrectRefusals, totalStandard);

        assertTrue(hit5Rate >= 70.0, "Hit@5 should be >= 70%");
        assertTrue(abstentionRate >= 80.0, "Correct abstention rate should be >= 80%");
        assertTrue(clarificationRate >= 66.0, "Clarification trigger rate should be >= 66%");
    }

    private int evaluateRetrievalRank(EvalQuestion q) {
        String rewritten = queryRewriter.rewrite(q.question(), List.of());

        var dense = vectorStoreManager.getStore().search(
                dev.langchain4j.store.embedding.EmbeddingSearchRequest.builder()
                        .queryEmbedding(embeddingModel.embed(rewritten).content())
                        .maxResults(30)
                        .minScore(0.20)
                        .build()).matches();

        var bm25 = vectorStoreManager.getBm25Index().search(rewritten);
        var fused = rrFusion.fuse(dense, bm25, vectorStoreManager.getBm25Index().tokenize(rewritten), 5);

        for (int rank = 0; rank < fused.size(); rank++) {
            String text = fused.get(rank).segment().text().toLowerCase();
            if (q.expectedKeywords() != null && !q.expectedKeywords().isEmpty()) {
                boolean matchesKeyword = q.expectedKeywords().stream().anyMatch(k -> text.contains(k.toLowerCase()));
                if (matchesKeyword) return rank + 1;
            }
        }
        return -1;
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
