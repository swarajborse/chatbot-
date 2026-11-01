package com.wce.smartbot.controller;

import com.wce.smartbot.dto.ChatRequest;
import com.wce.smartbot.dto.ChatResponse;
import com.wce.smartbot.service.ChatService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping("/chat")
    public ResponseEntity<ChatResponse> chat(@Valid @RequestBody ChatRequest request) {
        log.info("Chat request: {}", request.question());
        ChatResponse response = chatService.chat(request.question(), request.history());
        log.info("Response generated in {}ms with {} sources",
                response.responseTimeMs(), response.sources().size());
        return ResponseEntity.ok(response);
    }
}
