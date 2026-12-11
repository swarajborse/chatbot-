package com.wce.smartbot.controller;

import com.wce.smartbot.config.VectorStoreManager;
import com.wce.smartbot.service.IngestionService;
import com.wce.smartbot.service.ScrapedPageCache;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HealthController {

    private final VectorStoreManager vectorStoreManager;
    private final ScrapedPageCache scrapedPageCache;
    private final IngestionService ingestionService;
    private final ChatLanguageModel chatModel;
    private final String geminiModel;

    public HealthController(
            VectorStoreManager vectorStoreManager,
            ScrapedPageCache scrapedPageCache,
            IngestionService ingestionService,
            @Autowired(required = false) ChatLanguageModel chatModel,
            @Value("${app.gemini.model:gemini-2.5-flash}") String geminiModel) {
        this.vectorStoreManager = vectorStoreManager;
        this.scrapedPageCache = scrapedPageCache;
        this.ingestionService = ingestionService;
        this.chatModel = chatModel;
        this.geminiModel = geminiModel;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("status", "UP");
        status.put("llmConfigured", chatModel != null);
        status.put("model", chatModel != null ? geminiModel : null);
        status.put("vectorStorePath", vectorStoreManager.getStorePath());
        status.put("indexedSegments", vectorStoreManager.getSegmentCount());
        status.put("indexedDocuments", vectorStoreManager.getDocumentCount());
        status.put("cachedResources", scrapedPageCache.size());
        status.put("ingestionInProgress", ingestionService.isIngestionInProgress());
        status.put("lastIngestedAt", vectorStoreManager.getLastUpdated() != null
                ? vectorStoreManager.getLastUpdated().toString() : null);
        status.put("timestamp", Instant.now().toString());
        return ResponseEntity.ok(status);
    }
}
