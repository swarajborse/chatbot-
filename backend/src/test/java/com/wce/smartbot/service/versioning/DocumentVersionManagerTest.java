package com.wce.smartbot.service.versioning;

import com.wce.smartbot.service.metadata.MetadataEnricher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DocumentVersionManagerTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Tracks new documents, unchanged duplicates, and updated versions")
    void versionLifecycle() {
        MetadataEnricher enricher = new MetadataEnricher();
        String versionFilePath = tempDir.resolve("test-versions.json").toString();
        DocumentVersionManager manager = new DocumentVersionManager(enricher, versionFilePath);

        String url = "https://walchandsangli.ac.in/fees/btech";
        String title = "B.Tech Fee Structure";
        String initialContent = "Tuition Fee: ₹86,225 for AY 2024-25";

        // 1. First registration -> NEW (version 1)
        DocumentVersionManager.IngestCheckResult res1 =
                manager.processDocument(url, title, initialContent, "2024-25");
        assertEquals(DocumentVersionManager.IngestAction.NEW, res1.action());
        assertEquals(1, res1.record().version());
        assertEquals(DocumentVersionManager.DocumentStatus.ACTIVE, res1.record().status());

        // 2. Same content processed again -> DUPLICATE_UNCHANGED (still version 1)
        DocumentVersionManager.IngestCheckResult res2 =
                manager.processDocument(url, title, initialContent, "2024-25");
        assertEquals(DocumentVersionManager.IngestAction.DUPLICATE_UNCHANGED, res2.action());
        assertEquals(1, res2.record().version());

        // 3. Updated content -> UPDATED (version 2)
        String updatedContent = "Revised Tuition Fee: ₹93,685 for AY 2024-25";
        DocumentVersionManager.IngestCheckResult res3 =
                manager.processDocument(url, title, updatedContent, "2024-25");
        assertEquals(DocumentVersionManager.IngestAction.UPDATED, res3.action());
        assertEquals(2, res3.record().version());
        assertEquals(DocumentVersionManager.DocumentStatus.ACTIVE, res3.record().status());
    }
}

