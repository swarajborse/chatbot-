package com.wce.smartbot.service;

import com.wce.smartbot.config.VectorStoreManager;
import com.wce.smartbot.service.metadata.MetadataEnricher;
import com.wce.smartbot.service.retrieval.BM25Index;
import com.wce.smartbot.service.versioning.DocumentVersionManager;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class IngestionServiceTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Incremental ingestion reuses embeddings for unchanged pages and skips manual FAQ data")
    void incrementalIngest_reusesUnchangedEmbeddings() {
        EmbeddingModel baseModel = new AllMiniLmL6V2EmbeddingModel();
        AtomicInteger embedCalls = new AtomicInteger();

        EmbeddingModel countingModel = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
                embedCalls.addAndGet(textSegments.size());
                return baseModel.embedAll(textSegments);
            }
        };

        String url = "https://walchandsangli.ac.in/campus-life/library/";
        String content = "The Ajit Gulabchand Central Library at WCE Sangli provides books, IEEE journals, e-resources, and reading rooms for students and faculty.";

        WebScraperService stubScraper = new WebScraperService() {
            @Override
            public DetailedScrapedPage scrapePageDetailed(String targetUrl, String etag, String lastModified) {
                return new DetailedScrapedPage(
                        url, "Central Library", content,
                        "Mon, 01 Sep 2026 10:00:00 GMT", "\"v1\"", "2026-09-01",
                        List.of(), List.of()
                );
            }
        };
        PdfScraperService stubPdf = new PdfScraperService();
        ScrapedPageCache cache = new ScrapedPageCache(tempDir.resolve("cache.json").toString(), 24);
        BM25Index bm25 = new BM25Index();
        VectorStoreManager storeManager = new VectorStoreManager(tempDir.resolve("embeddings.json").toString(), bm25);
        MetadataEnricher enricher = new MetadataEnricher();
        DocumentVersionManager versionManager = new DocumentVersionManager(
                enricher, tempDir.resolve("versions.json").toString());

        IngestionService service = new IngestionService(
                stubScraper, stubPdf, cache, countingModel, storeManager, enricher, versionManager);

        // Run 1: Initial ingest
        IngestionService.IngestionResult res1 = service.ingest(List.of(url), false);
        assertThat(res1.pagesScraped()).isEqualTo(1);
        assertThat(res1.chunksCreated()).isGreaterThanOrEqualTo(1);
        assertThat(res1.chunksReused()).isZero();
        assertThat(embedCalls.get()).isEqualTo(res1.chunksCreated());
        // Verify NO static manual FAQ entries were added
        assertThat(storeManager.getDocumentCount()).isEqualTo(1);

        int firstRunEmbeds = embedCalls.get();

        // Run 2: Incremental ingest (hits cache, content unchanged -> reuses vectors without embedding)
        IngestionService.IngestionResult res2 = service.ingest(List.of(url), true);
        assertThat(res2.pagesCachedHit()).isEqualTo(1);
        assertThat(res2.chunksReused()).isEqualTo(res1.chunksCreated());
        assertThat(embedCalls.get()).isEqualTo(firstRunEmbeds);
    }
}
