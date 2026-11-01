package com.wce.smartbot.config;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Manages the lifecycle of the in-memory vector store.
 * <p>
 * On startup it loads from a JSON file (if one exists).
 * During ingestion the store can be atomically replaced so that
 * in-flight chat requests are never disrupted.
 */
@Component
public class VectorStoreManager {

    private static final Logger log = LoggerFactory.getLogger(VectorStoreManager.class);

    private volatile InMemoryEmbeddingStore<TextSegment> store;
    private final String storePath;

    public VectorStoreManager(
            @Value("${app.vector-store.path:./data/embeddings.json}") String storePath) {
        this.storePath = storePath;
        loadStore();
    }

    private void loadStore() {
        Path path = Path.of(storePath);
        if (Files.exists(path)) {
            log.info("Loading embedding store from {}", path.toAbsolutePath());
            try {
                store = InMemoryEmbeddingStore.fromFile(path);
                log.info("Embedding store loaded successfully");
            } catch (Exception e) {
                log.warn("Failed to load store from file, starting empty: {}", e.getMessage());
                store = new InMemoryEmbeddingStore<>();
            }
        } else {
            log.info("No existing embedding store found — starting empty (run /api/ingest to populate)");
            store = new InMemoryEmbeddingStore<>();
        }
    }

    /** Returns the current store for read operations (search). */
    public InMemoryEmbeddingStore<TextSegment> getStore() {
        return store;
    }

    /** Atomically replaces the store and persists the new one to disk. */
    public synchronized void replaceStore(InMemoryEmbeddingStore<TextSegment> newStore) {
        try {
            Path path = Path.of(storePath);
            Files.createDirectories(path.getParent());
            newStore.serializeToFile(path);
            this.store = newStore;
            log.info("Embedding store replaced and saved to {}", path.toAbsolutePath());
        } catch (Exception e) {
            log.error("Failed to persist embedding store", e);
            // Still swap the in-memory reference so current session works
            this.store = newStore;
        }
    }

    public String getStorePath() {
        return storePath;
    }
}
