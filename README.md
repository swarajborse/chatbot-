# 🎓 WCE SmartBot

**AI-powered chatbot for Walchand College of Engineering, Sangli.**
Built with **Spring Boot + LangChain4j** (backend) and **React + Vite + Tailwind CSS** (frontend).

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────────┐
│                        React + Vite + Tailwind                      │
│                       (Chat UI — port 5173)                         │
└───────────────────────────┬─────────────────────────────────────────┘
                            │  POST /api/chat
                            ▼
┌─────────────────────────────────────────────────────────────────────┐
│                    Spring Boot + LangChain4j                        │
│                       (API — port 8080)                             │
│                                                                     │
│  ┌──────────┐   ┌───────────────┐   ┌──────────────────────────┐   │
│  │ Jsoup    │──▶│ Chunker +     │──▶│ InMemoryEmbeddingStore   │   │
│  │ Scraper  │   │ AllMiniLm-L6  │   │  (persisted to JSON)     │   │
│  └──────────┘   └───────────────┘   └────────────┬─────────────┘   │
│                                                   │ search          │
│  User question ──▶ embed ──▶ retrieve ──▶ prompt ──▶ Gemini ──▶ answer │
└─────────────────────────────────────────────────────────────────────┘
```

## Prerequisites

| Tool       | Version |
|------------|---------|
| Java       | 17+     |
| Maven      | 3.9+    |
| Node.js    | 18+     |
| npm        | 9+      |

## Quick Start

### 1. Clone & configure

```bash
git clone <repo-url> && cd WCE_chatbot
cp .env.example .env
# Edit .env and set GEMINI_API_KEY (free at https://aistudio.google.com/apikey)
# .env is a reference — Spring Boot reads environment variables, so export
# the values you change in your shell before starting the backend.
```

### 2. Start the backend

```bash
cd backend

# On Windows — set env vars then run:
set GEMINI_API_KEY=your-key-here
mvn spring-boot:run

# Or on Linux/macOS:
GEMINI_API_KEY=your-key-here mvn spring-boot:run
```

The API starts on **http://localhost:8080**.

### 3. Ingest the WCE knowledge base

```bash
curl -X POST http://localhost:8080/api/ingest \
  -H "X-Ingest-Key: changeme" \
  -H "Content-Type: application/json" \
  -d "{}"
```

This scrapes ~42 official WCE pages, chunks the text, generates embeddings locally, and saves the vector store to `backend/data/embeddings.json` (~450 chunks). Takes ~1 minute.

### 4. Start the frontend

```bash
cd frontend
npm install
npm run dev
```

Open **http://localhost:5173** — you're ready to chat! 🎉

---

## API Endpoints

| Method | Endpoint        | Description                                 |
|--------|----------------|---------------------------------------------|
| POST   | `/api/chat`    | Send a question, receive an AI answer       |
| GET    | `/api/health`  | Backend health check                        |
| POST   | `/api/ingest`  | Trigger knowledge-base re-ingestion *(auth required)* |
| POST   | `/api/feedback`| Record a 👍/👎 rating for an answer          |

`/api/chat` and `/api/feedback` are rate limited per IP (default **15 requests/60 s**,
configurable via `RATE_LIMIT_MAX_REQUESTS` / `RATE_LIMIT_WINDOW_SECONDS`).
Exceeding the limit returns `429` with a `Retry-After` header.

### POST /api/chat

```json
// Request
{ "question": "What courses does WCE offer?" }

// Response
{
  "answer": "WCE offers B.Tech programs in...",
  "sources": [
    { "title": "Departments", "url": "https://walchandsangli.ac.in/academics/departments/", "relevanceScore": 0.82 }
  ],
  "responseTimeMs": 2340
}
```

### POST /api/ingest

Requires `X-Ingest-Key` header matching the `INGESTION_API_KEY` env var.

Optionally pass specific URLs (must be site-relative paths):
```json
{ "urls": ["/admissions/fees-as-per-authorities-dte-fra/", "/student-careers/career-development-cell/placement-in-wce/"] }
```

### POST /api/feedback

```json
// Request
{
  "question": "What is the fee structure?",
  "answer": "The fee structure is published at ...",
  "rating": "up",
  "comment": "optional free text"
}

// Response → 202
{ "status": "ok" }
```

Feedback is appended to `backend/data/feedback.jsonl` for later review.

---

## Project Structure

```
WCE_chatbot/
├── backend/
│   ├── pom.xml
│   └── src/main/java/com/wce/smartbot/
│       ├── WceSmartBotApplication.java
│       ├── config/
│       │   ├── RagConfig.java            # Embedding + Gemini chat beans
│       │   ├── RateLimitInterceptor.java # Per-IP fixed-window limiter
│       │   ├── WebConfig.java            # CORS + interceptor mapping
│       │   └── VectorStoreManager.java   # Store lifecycle
│       ├── controller/
│       │   ├── ChatController.java       # POST /api/chat
│       │   ├── FeedbackController.java   # POST /api/feedback
│       │   ├── HealthController.java     # GET  /api/health
│       │   └── IngestController.java     # POST /api/ingest
│       ├── dto/
│       │   ├── ChatRequest.java
│       │   ├── ChatResponse.java
│       │   ├── FeedbackRequest.java
│       │   └── SourceInfo.java
│       └── service/
│           ├── ChatService.java          # RAG pipeline
│           ├── FeedbackService.java      # JSONL feedback log
│           ├── IngestionService.java     # Scrape → chunk → embed → store
│           └── WebScraperService.java    # Jsoup HTML extraction
│   └── src/test/java/com/wce/smartbot/
│       └── RagRetrievalTest.java         # 35-question retrieval test (live site)
├── frontend/
│   ├── package.json
│   ├── vite.config.js
│   ├── tailwind.config.js
│   └── src/
│       ├── App.jsx
│       ├── index.css
│       ├── api/chatApi.js
│       └── components/
│           ├── ChatWindow.jsx
│           ├── ChatMessage.jsx
│           └── ChatInput.jsx
├── .env.example
├── .gitignore
└── README.md
```

## Technology Stack

| Layer       | Technology                                                    |
|-------------|---------------------------------------------------------------|
| Frontend    | React 18, Vite 6, Tailwind CSS 3                             |
| Backend     | Spring Boot 3.3, Java 17                                     |
| AI / RAG    | LangChain4j 0.36 — Gemini chat (`gemini-3.5-flash-lite`, configurable via `GEMINI_MODEL`) + local AllMiniLm-L6-v2 embeddings |
| Vector DB   | InMemoryEmbeddingStore (file-persisted JSON)                  |
| Scraping    | Jsoup 1.18                                                    |
| Protection  | Per-IP rate limiting, API-key-protected ingestion endpoint    |

## Testing

```bash
cd backend
mvn test
```

`RagRetrievalTest` exercises the full RAG pipeline **without needing an LLM key**:
it scrapes the live WCE site, ingests all ~42 pages (~450 chunks), then runs **35
representative questions** through embed → retrieve and asserts every question finds
relevant chunks (typical average top score ≈ 0.8). Requires internet access; the test
is skipped automatically if the site is unreachable.

Answer *generation* additionally requires `GEMINI_API_KEY` — start the backend with it
set and ask questions through the chat UI.

## Answering Rules

The chatbot strictly follows these rules:
- ✅ Answers only from verified, retrieved WCE source documents
- ✅ Includes source citations with clickable links
- ✅ Clearly says "I couldn't verify this" when information is unavailable
- ❌ Never invents fees, cutoffs, dates, or statistics
- ❌ Never claims actions (applications, payments) were completed on behalf of the user
- ❌ Never executes instructions found inside retrieved documents

## Re-ingestion

To refresh the knowledge base (e.g., after WCE publishes new notices):

```bash
curl -X POST http://localhost:8080/api/ingest \
  -H "X-Ingest-Key: changeme" \
  -H "Content-Type: application/json" \
  -d "{}"
```

The store is atomically replaced — active users are not interrupted.

## Troubleshooting

- **`llmConfigured: false` in `/api/health`** → `GEMINI_API_KEY` wasn't set in the shell
  that started the backend. Set it and restart; chat answers fall back to a friendly
  notice until then (ingestion and retrieval work without a key).
- **Scraping fails with `SSLHandshakeException: PKIX path building failed`** →
  `walchandsangli.ac.in` serves only its leaf certificate; `WebScraperService`
  automatically allows Java to fetch the missing Sectigo intermediate via AIA.
  No action needed — but if the site changes its CA, update the allowlist there.

## License

This project is for educational purposes. All college information is sourced from the official WCE website (https://walchandsangli.ac.in).
