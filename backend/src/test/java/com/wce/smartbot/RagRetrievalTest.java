package com.wce.smartbot;

import com.wce.smartbot.config.VectorStoreManager;
import com.wce.smartbot.service.IngestionService;
import com.wce.smartbot.service.WebScraperService;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * End-to-end RAG pipeline test (no LLM required):
 * scrape → chunk → embed → vector store → retrieval for 30+ questions.
 */
@SpringBootTest(properties = {
        "app.vector-store.path=target/test-data/embeddings.json"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RagRetrievalTest {

    private static final double MIN_SCORE = 0.2;

    private static final List<String> QUESTIONS = List.of(
            "What courses does WCE offer?",
            "How can I get admission to WCE?",
            "What is the fee structure for B.Tech?",
            "Which departments are available at WCE?",
            "What are the placement statistics?",
            "What facilities are available on campus?",
            "Tell me about the hostel facilities",
            "What are the library timings?",
            "What is the vision and mission of WCE?",
            "What is the cut-off for computer engineering?",
            "Does WCE offer postgraduate courses?",
            "What scholarships are available?",
            "What is the contact number of the college?",
            "Where is WCE located?",
            "Tell me about the Computer Science department",
            "What is the intake for Information Technology?",
            "Who is the principal of WCE?",
            "What is the NIRF ranking of WCE?",
            "Are there sports facilities?",
            "What student clubs exist at WCE?",
            "How do I apply for UG admission?",
            "Tell me about internships at WCE",
            "What research activities happen at WCE?",
            "Is WCE an autonomous institute?",
            "When was WCE established?",
            "What accreditation does WCE have?",
            "How do I reach WCE Sangli?",
            "What are the eligibility criteria for M.Tech?",
            "Which companies visit for placements?",
            "Tell me about the Civil Engineering department",
            "What extracurricular activities are offered?",
            "Is hostel accommodation available for girls?",
            "What is the admission process for PG courses?",
            "Tell me about the Electrical Engineering department",
            "Does WCE have an ETC department?"
    );

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private WebScraperService scraperService;

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    private VectorStoreManager vectorStoreManager;

    @Test
    @Order(1)
    void ingestFullKnowledgeBase() {
        assumeTrue(siteReachable(), "walchandsangli.ac.in unreachable — skipping network test");

        IngestionService.IngestionResult result = ingestionService.ingest(null);

        System.out.printf("Ingested %d pages → %d chunks (%d errors) in %dms%n",
                result.pagesScraped(), result.chunksCreated(), result.errors(), result.durationMs());

        assertTrue(result.pagesScraped() >= 40,
                "Expected at least 40 pages scraped, got " + result.pagesScraped());
        assertTrue(result.chunksCreated() >= 100,
                "Expected at least 100 chunks, got " + result.chunksCreated());
        assertTrue(result.errors() <= 5,
                "Too many scrape failures: " + result.errorDetails());
    }

    @Test
    @Order(2)
    void retrievalFindsRelevantChunksFor30PlusQuestions() {
        assumeTrue(siteReachable(), "walchandsangli.ac.in unreachable — skipping network test");

        int pass = 0;
        double scoreSum = 0;
        StringBuilder failures = new StringBuilder();

        for (String question : QUESTIONS) {
            Embedding queryEmbedding = embeddingModel.embed(question).content();
            EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                    .queryEmbedding(queryEmbedding)
                    .maxResults(3)
                    .minScore(MIN_SCORE)
                    .build();
            EmbeddingSearchResult<TextSegment> result = vectorStoreManager.getStore().search(request);
            List<EmbeddingMatch<TextSegment>> matches = result.matches();

            if (matches.isEmpty()) {
                failures.append("\n  ✗ \"").append(question)
                        .append("\" — no match ≥ ").append(MIN_SCORE);
            } else {
                double top = matches.get(0).score();
                scoreSum += top;
                pass++;
                System.out.printf("  ✓ %.3f  %s%n", top, question);
            }
        }

        System.out.printf("%nRetrieval: %d/%d questions matched (avg top score %.3f)%n",
                pass, QUESTIONS.size(), pass == 0 ? 0 : scoreSum / pass);

        if (failures.length() > 0) {
            fail("Questions with weak retrieval:" + failures);
        }
        assertTrue(pass >= 30, "Expected ≥30 questions to retrieve relevant chunks");
        assertFalse(QUESTIONS.isEmpty());
    }

    private boolean siteReachable() {
        try {
            return Jsoup.connect("https://walchandsangli.ac.in/")
                    .userAgent("WCE-SmartBot-Test")
                    .timeout(10_000)
                    .execute()
                    .statusCode() < 400;
        } catch (Exception e) {
            return false;
        }
    }
}
