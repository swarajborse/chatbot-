package com.wce.smartbot.service.versioning;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.wce.smartbot.service.metadata.MetadataEnricher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks document versioning, duplicate detection, and update status.
 * Supports deferred batched persistence during bulk ingestion runs.
 */
@Service
public class DocumentVersionManager {

    private static final Logger log = LoggerFactory.getLogger(DocumentVersionManager.class);

    private final Path versionFilePath;
    private final ObjectMapper mapper;
    private final MetadataEnricher metadataEnricher;
    private final Map<String, DocumentRecord> registry;

    public enum DocumentStatus {
        ACTIVE,
        SUPERSEDED
    }

    public enum IngestAction {
        NEW,
        UPDATED,
        DUPLICATE_UNCHANGED
    }

    public record DocumentRecord(
            String url,
            String title,
            String contentHash,
            int version,
            String academicYear,
            DocumentStatus status,
            Instant lastUpdated
    ) {}

    public record IngestCheckResult(
            IngestAction action,
            DocumentRecord record
    ) {}

    public DocumentVersionManager(
            MetadataEnricher metadataEnricher,
            @Value("${app.ingestion.version-path:./data/document-versions.json}") String versionPath) {
        this.metadataEnricher = metadataEnricher;
        this.versionFilePath = Path.of(versionPath);
        this.mapper = new ObjectMapper()
                .findAndRegisterModules()
                .enable(SerializationFeature.INDENT_OUTPUT);
        this.registry = loadRegistry();
    }

    public synchronized IngestCheckResult processDocument(
            String url, String title, String content, String academicYear) {
        return processDocument(url, title, content, academicYear, true);
    }

    public synchronized IngestCheckResult processDocument(
            String url, String title, String content, String academicYear, boolean persistImmediately) {
        String hash = metadataEnricher.computeContentHash(content);
        DocumentRecord existing = registry.get(url);

        if (existing == null) {
            DocumentRecord newRecord = new DocumentRecord(
                    url, title, hash, 1, academicYear, DocumentStatus.ACTIVE, Instant.now());
            registry.put(url, newRecord);
            if (persistImmediately) persistRegistry();
            log.info("Registered new document v1: {} ({})", title, url);
            return new IngestCheckResult(IngestAction.NEW, newRecord);
        }

        if (existing.contentHash().equals(hash)) {
            log.debug("Document unchanged (v{}): {}", existing.version(), title);
            return new IngestCheckResult(IngestAction.DUPLICATE_UNCHANGED, existing);
        }

        int newVersion = existing.version() + 1;
        DocumentRecord updatedRecord = new DocumentRecord(
                url, title, hash, newVersion, academicYear, DocumentStatus.ACTIVE, Instant.now());
        registry.put(url, updatedRecord);
        if (persistImmediately) persistRegistry();
        log.info("Document updated from v{} to v{}: {}", existing.version(), newVersion, title);
        return new IngestCheckResult(IngestAction.UPDATED, updatedRecord);
    }

    public synchronized void flush() {
        persistRegistry();
    }

    public Optional<DocumentRecord> getRecord(String url) {
        return Optional.ofNullable(registry.get(url));
    }

    public int size() {
        return registry.size();
    }

    private Map<String, DocumentRecord> loadRegistry() {
        if (!Files.exists(versionFilePath)) {
            return new ConcurrentHashMap<>();
        }
        try {
            Map<String, DocumentRecord> loaded = mapper.readValue(
                    versionFilePath.toFile(),
                    new TypeReference<Map<String, DocumentRecord>>() {});
            log.info("Loaded {} document version records from {}", loaded.size(), versionFilePath.toAbsolutePath());
            return new ConcurrentHashMap<>(loaded);
        } catch (IOException e) {
            log.warn("Failed to load document version file, starting fresh: {}", e.getMessage());
            return new ConcurrentHashMap<>();
        }
    }

    private void persistRegistry() {
        try {
            Path parent = versionFilePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = versionFilePath.resolveSibling(versionFilePath.getFileName() + ".tmp");
            mapper.writeValue(tmp.toFile(), registry);
            Files.move(tmp, versionFilePath, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Failed to persist document versions: {}", e.getMessage());
        }
    }
}
