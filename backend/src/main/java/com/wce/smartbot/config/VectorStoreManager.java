package com.wce.smartbot.config;

import com.wce.smartbot.service.retrieval.BM25Index;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.*;

/**
 * Manages the lifecycle of the in-memory vector store and BM25 index.
 *
 * <p>Persists the store atomically via a temporary file, maintains a per-URL lookup
 * of active {@link EmbeddingMatch} entries (used by incremental ingestion to skip
 * re-embedding unchanged documents), and rebuilds the {@link BM25Index} atomically.</p>
 */
@Component
public class VectorStoreManager {

    private static final Logger log = LoggerFactory.getLogger(VectorStoreManager.class);
    private static final int EMBEDDING_DIM = 384; // AllMiniLmL6V2

    private volatile InMemoryEmbeddingStore<TextSegment> store;
    private volatile Map<String, List<EmbeddingMatch<TextSegment>>> matchesByUrl = Map.of();
    private volatile int segmentCount = 0;
    private volatile Instant lastUpdated;

    private final String storePath;
    private final BM25Index bm25Index;

    public VectorStoreManager(
            @Value("${app.vector-store.path:./data/embeddings.json}") String storePath,
            BM25Index bm25Index) {
        this.storePath = storePath;
        this.bm25Index = bm25Index;
        loadStore();
    }

    private void loadStore() {
        Path path = Path.of(storePath);
        if (Files.exists(path)) {
            log.info("Loading embedding store from {}", path.toAbsolutePath());
            try {
                store = InMemoryEmbeddingStore.fromFile(path);
                lastUpdated = Files.getLastModifiedTime(path).toInstant();
                log.info("Embedding store loaded — rebuilding BM25 index");
                rebuildIndexes();
            } catch (Exception e) {
                log.warn("Failed to load store from file, starting empty: {}", e.getMessage());
                store = new InMemoryEmbeddingStore<>();
            }
        } else {
            log.info("No existing embedding store found — starting empty (run /api/ingest to populate)");
            store = new InMemoryEmbeddingStore<>();
        }
    }

    public InMemoryEmbeddingStore<TextSegment> getStore() {
        return store;
    }

    public BM25Index getBm25Index() {
        return bm25Index;
    }

    public int getSegmentCount() {
        return segmentCount;
    }

    public int getDocumentCount() {
        return matchesByUrl.size();
    }

    public Instant getLastUpdated() {
        return lastUpdated;
    }

    /**
     * Returns existing embedded segments for a canonical document URL, or empty list.
     * Used during incremental ingestion to skip re-embedding unchanged documents.
     */
    public List<EmbeddingMatch<TextSegment>> getExistingMatchesForUrl(String url) {
        if (url == null) return List.of();
        return matchesByUrl.getOrDefault(url, List.of());
    }

    /**
     * Atomically replaces the vector store, persists it to disk via temp file swap,
     * and rebuilds the BM25 index and per-URL match map.
     */
    public synchronized void replaceStore(InMemoryEmbeddingStore<TextSegment> newStore) {
        try {
            Path path = Path.of(storePath);
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            newStore.serializeToFile(tmp);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            this.store = newStore;
            this.lastUpdated = Instant.now();
            log.info("Embedding store replaced and saved to {}", path.toAbsolutePath());
        } catch (Exception e) {
            log.error("Failed to persist embedding store", e);
            this.store = newStore;
            this.lastUpdated = Instant.now();
        }
        rebuildIndexes();
    }

    private void rebuildIndexes() {
        try {
            Embedding zeroVector = Embedding.from(new float[EMBEDDING_DIM]);
            EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                    .queryEmbedding(zeroVector)
                    .maxResults(250_000)
                    .minScore(0.0)
                    .build();

            List<EmbeddingMatch<TextSegment>> matches = store.search(request).matches();
            List<TextSegment> segments = new ArrayList<>(matches.size());
            Map<String, List<EmbeddingMatch<TextSegment>>> byUrl = new LinkedHashMap<>();

            for (EmbeddingMatch<TextSegment> match : matches) {
                TextSegment seg = match.embedded();
                segments.add(seg);
                String url = seg.metadata().getString("url");
                if (url != null && !url.isBlank()) {
                    byUrl.computeIfAbsent(url, k -> new ArrayList<>()).add(match);
                }
            }

            bm25Index.buildIndex(segments);
            this.matchesByUrl = Collections.unmodifiableMap(byUrl);
            this.segmentCount = segments.size();
            log.info("Indexes rebuilt — {} segments across {} URLs", segments.size(), byUrl.size());
        } catch (Exception e) {
            log.warn("Index rebuild failed: {}", e.getMessage());
        }
    }

    public String getStorePath() {
        return storePath;
    }
}
