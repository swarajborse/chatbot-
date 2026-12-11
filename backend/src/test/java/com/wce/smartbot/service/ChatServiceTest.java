package com.wce.smartbot.service;

import com.wce.smartbot.config.VectorStoreManager;
import com.wce.smartbot.dto.ChatRequest;
import com.wce.smartbot.dto.ChatResponse;
import com.wce.smartbot.service.retrieval.BM25Index;
import com.wce.smartbot.service.retrieval.MetadataFilter;
import com.wce.smartbot.service.retrieval.QueryRewriter;
import com.wce.smartbot.service.retrieval.ReciprocalRankFusion;
import com.wce.smartbot.service.retrieval.ResultReranker;
import com.wce.smartbot.service.validation.AbstentionEngine;
import com.wce.smartbot.service.validation.CitationValidator;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatServiceTest {

    private FakeChatModel fakeChatModel;
    private EmbeddingModel embeddingModel;
    private VectorStoreManager vectorStoreManager;
    private BM25Index bm25Index;
    private InMemoryEmbeddingStore<TextSegment> embeddingStore;
    private QueryRewriter queryRewriter;
    private MetadataFilter metadataFilter;
    private ReciprocalRankFusion rrFusion;
    private ResultReranker resultReranker;
    private AbstentionEngine abstentionEngine;
    private CitationValidator citationValidator;

    private ChatService chatService;

    static class FakeChatModel implements ChatLanguageModel {
        String responseToReturn = "Default response";
        int callCount = 0;
        List<ChatMessage> lastMessages = null;

        @Override
        public String generate(String userMessage) {
            callCount++;
            return responseToReturn;
        }

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            callCount++;
            lastMessages = messages;
            return Response.from(AiMessage.from(responseToReturn));
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        java.nio.file.Files.deleteIfExists(java.nio.file.Path.of("target/test-data/embeddings.json"));
        fakeChatModel = new FakeChatModel();
        embeddingModel = new AllMiniLmL6V2EmbeddingModel();
        bm25Index = new BM25Index();
        embeddingStore = new InMemoryEmbeddingStore<>();
        vectorStoreManager = new VectorStoreManager("target/test-data/embeddings.json", bm25Index);

        queryRewriter = new QueryRewriter();
        metadataFilter = new MetadataFilter();
        rrFusion = new ReciprocalRankFusion();
        resultReranker = new ResultReranker();
        abstentionEngine = new AbstentionEngine();
        citationValidator = new CitationValidator();

        chatService = new ChatService(
                fakeChatModel,
                embeddingModel,
                vectorStoreManager,
                queryRewriter,
                metadataFilter,
                rrFusion,
                resultReranker,
                abstentionEngine,
                citationValidator
        );
    }

    @Test
    @DisplayName("Ambiguous fee query returns clarification question immediately without LLM invocation")
    void chat_ambiguousQueryReturnsClarification() {
        ChatResponse response = chatService.chat("What are the fees?", List.of());

        assertThat(response.answer()).contains("clarify which branch");
        assertThat(response.sources()).isEmpty();
        assertThat(fakeChatModel.callCount).isZero();
    }

    @Test
    @DisplayName("Unanswerable query with 0 retrieved results abstains without calling LLM")
    void chat_zeroResultsAbstains() {
        ChatResponse response = chatService.chat("What is the IT placement package for 2026?", List.of());

        assertThat(response.answer()).contains("Career Development Cell");
        assertThat(response.sources()).isEmpty();
        assertThat(fakeChatModel.callCount).isZero();
    }

    @Test
    @DisplayName("Unconfigured LLM returns clear configuration error")
    void chat_nullChatModelReturnsConfigError() {
        ChatService unconfigured = new ChatService(
                null,
                embeddingModel,
                vectorStoreManager,
                queryRewriter,
                metadataFilter,
                rrFusion,
                resultReranker,
                abstentionEngine,
                citationValidator
        );

        ChatResponse response = unconfigured.chat("What is WCE?", List.of());
        assertThat(response.answer()).contains("The AI model is not configured");
        assertThat(response.sources()).isEmpty();
    }

    @Test
    @DisplayName("Grounded query passes retrieved evidence with source date and validates citations")
    void chat_groundedQueryValidatesCitations() {
        Metadata meta = new Metadata();
        meta.put("title", "B.Tech Computer Engineering Fees 2024-25");
        meta.put("url", "https://walchandsangli.ac.in/fees/cse");
        meta.put("academicYear", "2024-25");
        meta.put("department", "CE");
        meta.put("documentType", "HTML");
        meta.put("publicationDate", "2024-07-15");

        String text = "Computer Engineering tuition fee for 2024-25 is 85000 rupees.";
        TextSegment seg = TextSegment.from(text, meta);
        embeddingStore.add(embeddingModel.embed(text).content(), seg);
        vectorStoreManager.replaceStore(embeddingStore);

        fakeChatModel.responseToReturn =
                "The Computer Engineering tuition fee for 2024-25 is 85000 rupees [Source 1].";

        ChatResponse response = chatService.chat("What is the Computer Engineering tuition fee for 2024-25?", List.of());

        assertThat(response.answer()).contains("[Source 1]");
        assertThat(response.sources()).hasSize(1);
        assertThat(response.sources().get(0).url()).isEqualTo("https://walchandsangli.ac.in/fees/cse");
        assertThat(fakeChatModel.callCount).isEqualTo(1);
        assertThat(fakeChatModel.lastMessages).hasSizeGreaterThanOrEqualTo(2);
        String userPrompt = fakeChatModel.lastMessages.get(fakeChatModel.lastMessages.size() - 1).toString();
        assertThat(userPrompt).contains("Source Date: 2024-07-15");
    }

    @Test
    @DisplayName("Lowercase pronoun 'it' does not filter out general college pages")
    void chat_lowercaseItPronounDoesNotFilterToITDepartment() {
        Metadata meta = new Metadata();
        meta.put("title", "WCE at Glance");
        meta.put("url", "https://walchandsangli.ac.in/about/wce-at-glance/");
        meta.put("academicYear", "General");
        meta.put("department", "General");
        meta.put("documentType", "HTML");

        String text = "Walchand College of Engineering Sangli was established in 1947 and became an autonomous institute in 2007.";
        embeddingStore.add(embeddingModel.embed(text).content(), TextSegment.from(text, meta));
        vectorStoreManager.replaceStore(embeddingStore);

        fakeChatModel.responseToReturn = "Yes, WCE is an autonomous institute granted autonomy in 2007 [Source 1].";

        ChatResponse response = chatService.chat("Is it an autonomous institute?", List.of(
                new ChatRequest.ConversationTurn("user", "Tell me about Walchand College of Engineering"),
                new ChatRequest.ConversationTurn("assistant", "WCE Sangli was established in 1947.")
        ));

        assertThat(response.sources()).hasSize(1);
        assertThat(response.sources().get(0).url()).contains("wce-at-glance");
    }
}
