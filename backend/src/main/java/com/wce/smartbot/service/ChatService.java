package com.wce.smartbot.service;

import com.wce.smartbot.config.VectorStoreManager;
import com.wce.smartbot.dto.ChatRequest;
import com.wce.smartbot.dto.ChatResponse;
import com.wce.smartbot.dto.SourceInfo;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Core RAG chat service.
 * <ol>
 *   <li>Rewrites the user question using conversation history for context.</li>
 *   <li>Embeds the (rewritten) question.</li>
 *   <li>Retrieves the top-k most relevant chunks from the vector store.</li>
 *   <li>Builds a grounded prompt and sends it to Gemini.</li>
 *   <li>Returns the answer together with de-duplicated source citations.</li>
 * </ol>
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ChatLanguageModel chatModel;
    private final EmbeddingModel embeddingModel;
    private final VectorStoreManager vectorStoreManager;

    @Value("${app.rag.max-results:10}")
    private int maxResults;

    @Value("${app.rag.min-score:0.3}")
    private double minScore;

    /** Maximum number of conversation turns to include in prompt context. */
    private static final int MAX_HISTORY_TURNS = 5;

    // ── System prompt — instructs the LLM on answering rules ───────────
    private static final String SYSTEM_PROMPT = """
            You are **WCE SmartBot**, the helpful, knowledgeable, and official AI assistant for
            **Walchand College of Engineering (WCE), Sangli**.

            ── YOUR ROLE & TONE ──────────────────────────────────────
            - Give direct, clear, conversational, and complete answers to questions from students, parents, and alumni.
            - Answer the actual question first with the concrete facts, numbers, names, and information.
            - DO NOT provide "Steps to find the answer", "How to look this up", or generic search tutorials when the user asked a factual question. Answer with the facts directly.
            - If an exact latest number or specific detail is not in the records, state the closest official verified data (e.g. previous year trend or general range) in 1-2 sentences without adding search steps.
            - Only explain step-by-step procedures if the user explicitly asked "how to" do something (e.g., "how to pay fees", "how to check attendance").
            - Use markdown (bullet points, bold text, markdown tables) to make information readable.

            ── ACCURACY & CONTEXT USAGE ──────────────────────────────
            1. Use the provided official WCE context to extract facts, names, figures, fees, placement stats, and procedures.
            2. When answering about branches, clarify whether a program is Government-Aided (Civil, Mech, Electrical, Electronics, CSE Aided) or Un-Aided (IT, AI&ML, CSE Un-Aided) and provide the relevant figures.
            3. Cite source names, URLs, or PDF references naturally at the end of your answer.
            ──────────────────────────────────────────────────────────

            ── CONTEXT FROM OFFICIAL WCE SOURCES ─────────────────────
            %s
            ──────────────────────────────────────────────────────────
            """;

    public ChatService(@Autowired(required = false) ChatLanguageModel chatModel,
                       EmbeddingModel embeddingModel,
                       VectorStoreManager vectorStoreManager) {
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
        this.vectorStoreManager = vectorStoreManager;
    }

    /* ─── Public API ───────────────────────────────────────────────────── */

    public ChatResponse chat(String question, List<ChatRequest.ConversationTurn> history) {
        long start = System.currentTimeMillis();

        // Guard: LLM not configured
        if (chatModel == null) {
            return new ChatResponse(
                    "⚠️ The AI model is not configured. Please set the `GEMINI_API_KEY` environment variable and restart the server.",
                    List.of(),
                    System.currentTimeMillis() - start);
        }

        // 0. Build a search query that incorporates conversation history
        //    so follow-up questions like "What about fees?" get proper context
        String searchQuery = buildSearchQuery(question, history);
        log.debug("Search query (after history enrichment): {}", searchQuery);

        // 1. Embed the enriched search query
        Embedding queryEmbedding = embeddingModel.embed(searchQuery).content();

        // 2. Retrieve a wide candidate pool, then re-rank — the local embedding model
        //    often scores generic overview pages above the exact target page, while
        //    word overlap (especially in page titles) reliably surfaces the right one.
        EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(queryEmbedding)
                .maxResults(Math.max(maxResults * 16, 80))
                .minScore(minScore)
                .build();

        EmbeddingSearchResult<TextSegment> searchResult =
                vectorStoreManager.getStore().search(searchRequest);
        List<EmbeddingMatch<TextSegment>> matches =
                rerank(searchResult.matches(), searchQuery, maxResults);

        // 3. Build context
        String context = buildContext(matches);

        // 4. Build the full prompt with conversation history
        String prompt = buildPrompt(context, question, history);

        String answer = null;
        String lastError = "";
        for (int attempt = 1; attempt <= 3 && answer == null; attempt++) {
            if (attempt > 1) {
                try {
                    Thread.sleep(750L * (attempt - 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                answer = chatModel.generate(prompt);
            } catch (Exception e) {
                lastError = e.getMessage() != null ? e.getMessage() : "";
                String lower = lastError.toLowerCase();
                boolean transientError = lastError.contains("503") || lastError.contains("502")
                        || lastError.contains("500") || lower.contains("unavailable")
                        || lower.contains("timeout") || lower.contains("temporar");
                log.warn("LLM attempt {}/3 failed: {}", attempt, lastError);
                if (!transientError) break;
            }
        }
        if (answer == null) {
            log.error("LLM generation failed after retries: {}", lastError);
            String lower = lastError.toLowerCase();
            if (lastError.contains("429") || lower.contains("quota")) {
                answer = "The AI service is handling a lot of requests right now. " +
                         "Please wait about a minute and try again.";
            } else {
                answer = "I'm sorry, I'm having trouble generating a response right now. " +
                         "Please try again later or contact the college directly at " +
                         "+91 233 2300383 / info@walchandsangli.ac.in.";
            }
        }

        // 5. De-duplicate sources
        List<SourceInfo> sources = extractSources(matches);

        return new ChatResponse(answer, sources, System.currentTimeMillis() - start);
    }

    /* ─── Internals ────────────────────────────────────────────────────── */

    // ── Acronym & synonym expansion for college terminology ───────────
    private static final Map<String, String> ACRONYM_MAP = Map.ofEntries(
            Map.entry("cse",    "computer engineering"),
            Map.entry("cs",     "computer engineering"),
            Map.entry("it",     "information technology"),
            Map.entry("mech",   "mechanical engineering"),
            Map.entry("civil",  "civil engineering"),
            Map.entry("elec",   "electrical engineering"),
            Map.entry("entc",   "electronics engineering"),
            Map.entry("etc",    "electronics engineering"),
            Map.entry("aiml",   "artificial intelligence machine learning"),
            Map.entry("ai",     "artificial intelligence"),
            Map.entry("dse",    "direct second year lateral entry"),
            Map.entry("atkt",   "backlog allowed to keep term examination ordinance"),
            Map.entry("tpo",    "career development cell cdc placement training officer"),
            Map.entry("cdc",    "career development cell training placement"),
            Map.entry("tfws",   "tuition fee waiver scheme"),
            Map.entry("cap",    "centralized admission process dte"),
            Map.entry("ise",    "in-semester evaluation"),
            Map.entry("mse",    "mid-semester examination"),
            Map.entry("ese",    "end-semester examination"),
            Map.entry("fra",    "fees regulating authority"),
            Map.entry("dte",    "directorate of technical education maharashtra"),
            Map.entry("nirf",   "national institutional ranking framework"),
            Map.entry("naac",   "national assessment accreditation council")
    );

    /**
     * Builds an enriched search query by prepending relevant conversation context
     * to the user's current question and expanding common college acronyms.
     */
    private String buildSearchQuery(String question, List<ChatRequest.ConversationTurn> history) {
        String baseQuery = question;
        if (history != null && !history.isEmpty()) {
            List<ChatRequest.ConversationTurn> recentHistory = history.stream()
                    .filter(t -> t != null && t.content() != null)
                    .collect(Collectors.toList());
            if (recentHistory.size() > MAX_HISTORY_TURNS * 2) {
                recentHistory = recentHistory.subList(
                        recentHistory.size() - MAX_HISTORY_TURNS * 2, recentHistory.size());
            }

            StringBuilder queryBuilder = new StringBuilder();
            for (ChatRequest.ConversationTurn turn : recentHistory) {
                if ("user".equals(turn.role())) {
                    queryBuilder.append(turn.content()).append(" ");
                }
            }
            queryBuilder.append(question);
            baseQuery = queryBuilder.toString().trim();
        }

        return expandAcronyms(baseQuery);
    }

    /**
     * Appends official full terms when students use common college abbreviations.
     */
    private String expandAcronyms(String query) {
        if (query == null || query.isBlank()) return query;
        StringBuilder expansions = new StringBuilder();
        String lowerQuery = query.toLowerCase();
        String[] tokens = lowerQuery.split("[^a-z0-9]+");
        for (String t : tokens) {
            String exp = ACRONYM_MAP.get(t);
            if (exp != null && !lowerQuery.contains(exp)) {
                expansions.append(" ").append(exp);
            }
        }
        return expansions.length() > 0 ? query + expansions.toString() : query;
    }

    /**
     * Builds the full prompt including system instructions, retrieved context,
     * conversation history, and the current question.
     */
    private String buildPrompt(String context, String question,
                               List<ChatRequest.ConversationTurn> history) {
        StringBuilder prompt = new StringBuilder();
        prompt.append(String.format(SYSTEM_PROMPT, context));

        // Include conversation history if available
        if (history != null && !history.isEmpty()) {
            prompt.append("\n── CONVERSATION HISTORY ───────────────────────────\n");
            List<ChatRequest.ConversationTurn> recentHistory = history;
            if (recentHistory.size() > MAX_HISTORY_TURNS * 2) {
                recentHistory = recentHistory.subList(
                        recentHistory.size() - MAX_HISTORY_TURNS * 2, recentHistory.size());
            }
            for (ChatRequest.ConversationTurn turn : recentHistory) {
                if (turn == null || turn.content() == null) continue;
                String role = "user".equals(turn.role()) ? "User" : "Assistant";
                prompt.append(role).append(": ").append(turn.content()).append("\n");
            }
            prompt.append("──────────────────────────────────────────────────\n");
        }

        prompt.append("\nUser question: ").append(question);
        return prompt.toString();
    }

    private String buildContext(List<EmbeddingMatch<TextSegment>> matches) {
        if (matches.isEmpty()) {
            return "(No relevant documents found in the knowledge base.)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < matches.size(); i++) {
            TextSegment seg  = matches.get(i).embedded();
            String title     = seg.metadata().getString("title");
            String url       = seg.metadata().getString("url");
            String docType   = seg.metadata().getString("documentType");
            String pageNum   = seg.metadata().getString("pageNumber");
            String category  = seg.metadata().getString("category");
            String dept      = seg.metadata().getString("department");

            sb.append("[Source ").append(i + 1).append("]\n");
            if (title    != null) sb.append("Title: ").append(title).append("\n");
            if (url      != null) sb.append("URL: ").append(url).append("\n");
            if (docType  != null) sb.append("Type: ").append(docType).append("\n");
            if (pageNum  != null) sb.append("Page: ").append(pageNum).append("\n");
            if (category != null) sb.append("Category: ").append(category).append("\n");
            if (dept != null && !"General".equals(dept))
                sb.append("Department: ").append(dept).append("\n");
            sb.append("Content:\n").append(seg.text()).append("\n\n");
        }
        return sb.toString();
    }

    private List<EmbeddingMatch<TextSegment>> rerank(List<EmbeddingMatch<TextSegment>> pool,
                                                     String question,
                                                     int keep) {
        if (pool.size() <= keep) return pool;
        Set<String> qTokens = tokenize(question);
        record Scored(EmbeddingMatch<TextSegment> match, double score) {}
        List<Scored> scored = new ArrayList<>(pool.size());
        for (EmbeddingMatch<TextSegment> m : pool) {
            TextSegment seg = m.embedded();
            Set<String> textTokens = tokenize(seg.text());
            Set<String> titleTokens = tokenize(seg.metadata().getString("title"));
            Set<String> urlTokens = tokenize(seg.metadata().getString("url"));
            double lex = overlap(qTokens, textTokens);
            double titleMatch = overlap(qTokens, titleTokens);
            double urlMatch = overlap(qTokens, urlTokens);
            scored.add(new Scored(m, m.score() + 0.10 * lex + 0.25 * titleMatch + 0.25 * urlMatch));
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed());
        List<EmbeddingMatch<TextSegment>> out = new ArrayList<>(keep);
        for (int i = 0; i < keep && i < scored.size(); i++) {
            out.add(scored.get(i).match());
        }
        return out;
    }

    private static final Set<String> STOPWORDS = Set.of(
            "what", "which", "who", "whom", "when", "where", "why", "how",
            "is", "are", "was", "were", "be", "been", "do", "does", "did",
            "can", "could", "should", "would", "will", "shall", "may", "might",
            "the", "a", "an", "of", "to", "in", "on", "at", "for", "from", "by",
            "and", "or", "not", "no", "as", "with", "about", "into", "than",
            "this", "that", "these", "those", "there", "here", "it", "its",
            "i", "me", "my", "we", "our", "you", "your", "tell", "please",
            "have", "has", "had", "get", "give", "show", "find", "need", "want",
            "wce", "walchand", "college", "engineering", "sangli", "institute",
            "any", "much", "more", "some", "all");

    private Set<String> tokenize(String text) {
        if (text == null) return Set.of();
        Set<String> tokens = new HashSet<>();
        for (String raw : text.toLowerCase().split("[^a-z0-9]+")) {
            if (raw.isEmpty() || STOPWORDS.contains(raw)) continue;
            String t = raw;
            if (t.length() > 3 && t.endsWith("s")) t = t.substring(0, t.length() - 1);
            if (t.length() >= 3 && !STOPWORDS.contains(t)) tokens.add(t);
        }
        return tokens;
    }

    private double overlap(Set<String> queryTokens, Set<String> docTokens) {
        if (queryTokens.isEmpty() || docTokens.isEmpty()) return 0.0;
        int hits = 0;
        for (String t : queryTokens) if (docTokens.contains(t)) hits++;
        return (double) hits / queryTokens.size();
    }

    private List<SourceInfo> extractSources(List<EmbeddingMatch<TextSegment>> matches) {
        Map<String, SourceInfo> seen = new LinkedHashMap<>();
        for (EmbeddingMatch<TextSegment> m : matches) {
            String url      = m.embedded().metadata().getString("url");
            String title    = m.embedded().metadata().getString("title");
            String docType  = m.embedded().metadata().getString("documentType");
            String pageStr  = m.embedded().metadata().getString("pageNumber");
            Integer pageNum = null;
            try {
                if (pageStr != null) pageNum = Integer.parseInt(pageStr);
            } catch (NumberFormatException ignored) { /* leave null */ }

            if (url != null && !seen.containsKey(url)) {
                seen.put(url, new SourceInfo(
                        title != null ? title : "WCE Page",
                        url,
                        Math.round(m.score() * 1000.0) / 1000.0,
                        docType != null ? docType : "HTML",
                        pageNum));
            }
        }
        return new ArrayList<>(seen.values());
    }
}
