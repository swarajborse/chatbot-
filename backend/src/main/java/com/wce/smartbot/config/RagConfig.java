package com.wce.smartbot.config;

import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configures the RAG components: the local embedding model and the
 * Gemini chat model. The chat model bean is only created when a
 * non-empty {@code app.gemini.api-key} is configured, so the app
 * still starts (and reports {@code llmConfigured=false}) without one.
 */
@Configuration
public class RagConfig {

    private static final Logger log = LoggerFactory.getLogger(RagConfig.class);

    @Bean
    public EmbeddingModel embeddingModel() {
        log.info("Initializing AllMiniLmL6V2 embedding model (local ONNX — no API key required)");
        return new AllMiniLmL6V2EmbeddingModel();
    }

    @Bean
    @ConditionalOnExpression("'${app.gemini.api-key:}' != ''")
    public ChatLanguageModel chatLanguageModel(
            @Value("${app.gemini.api-key}") String apiKey,
            @Value("${app.gemini.model}") String model,
            @Value("${app.gemini.temperature:0.3}") double temperature,
            @Value("${app.gemini.top-p:0.9}") double topP,
            @Value("${app.gemini.max-output-tokens:2048}") int maxOutputTokens) {

        log.info("Initializing Google Gemini chat model: {}", model);
        return GoogleAiGeminiChatModel.builder()
                .apiKey(apiKey)
                .modelName(model)
                .temperature(temperature)
                .topP(topP)
                .maxOutputTokens(maxOutputTokens)
                .build();
    }
}
