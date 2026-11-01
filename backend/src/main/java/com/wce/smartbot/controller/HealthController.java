package com.wce.smartbot.controller;

import com.wce.smartbot.config.VectorStoreManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.langchain4j.model.chat.ChatLanguageModel;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HealthController {

    private final VectorStoreManager vectorStoreManager;
    private final ChatLanguageModel chatModel;

    public HealthController(VectorStoreManager vectorStoreManager,
                            @Autowired(required = false) ChatLanguageModel chatModel) {
        this.vectorStoreManager = vectorStoreManager;
        this.chatModel = chatModel;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("status", "UP");
        status.put("llmConfigured", chatModel != null);
        status.put("vectorStorePath", vectorStoreManager.getStorePath());
        status.put("timestamp", Instant.now().toString());
        return ResponseEntity.ok(status);
    }
}
