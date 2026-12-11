# 🎓 WCE SmartBot

Official-website-grounded AI chatbot for **Walchand College of Engineering (WCE), Sangli** (`https://walchandsangli.ac.in/`).
Built with **Spring Boot 3 + LangChain4j** (backend) and **React + Vite + Tailwind CSS** (frontend).

---

## Architecture & RAG Data Flow

```
┌─────────────────────────────────────────────────────────────────────────┐
│                       React + Vite + Tailwind                           │
│                      (Chat UI — port 5173)                              │
└──────────────────────────────┬──────────────────────────────────────────┘
                               │  POST /api/chat
                               ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                    Spring Boot + LangChain4j                            │
│                       (API — port 8080)                                 │
│                                                                         │
│  1. Ambiguity Check ──▶ Ask clarification when standalone query lacks   │
│                         essential branch / year / category details      │
│  2. QueryRewriter   ──▶ Follow-up resolution, typo normalization,       │
│                         Marathi terms & safe WCE acronym expansion      │
│  3. MetadataFilter  ──▶ Academic year & department signal extraction    │
│  4. Hybrid Search   ──▶ Dense cosine (AllMiniLmL6V2) + field-weighted   │
│                         Okapi BM25 merged via Reciprocal Rank Fusion    │
│  5. ResultReranker  ──▶ Multi-signal scoring, per-URL diversity cap,    │
│                         recency tie-breaker & low-relevance pruning     │
│  6. AbstentionEngine──▶ Evidence sufficiency, future-year & injection   │
│                         guards (refuses when not on official WCE site)  │
│  7. ChatMessage LLM ──▶ SystemMessage + bounded conversation memory +   │
│                         context with source dates -> Google Gemini      │
│  8. CitationValidator─▶ Verifies [Source N] / [Source N, Page P] tags   │
└─────────────────────────────────────────────────────────────────────────┘
```

### Website Data Collection & Ingestion Pipeline

All chatbot knowledge is sourced **strictly** from `https://walchandsangli.ac.in/` (no manually written knowledge bases or external datasets):

1. **Discovery (`WebScraperService`)**:
   - Reads `robots.txt` (`Disallow:` rules and `Sitemap:` directives) and probes WordPress XML sitemaps (`/sitemap_index.xml`, `/wp-sitemap.xml`, `/sitemap.xml`).
   - Seeds a canonicalized BFS crawl from `/` + XML sitemaps + baseline WCE hub/department/admission paths (`maxPages=500`, `maxDepth=5` by default).
   - Normalizes `http`/`www` URLs, strips fragments and tracking parameters, deduplicates frontier items, and skips media/admin paths cleanly.
2. **HTML Extraction (`WebScraperService`)**:
   - Strips menus, headers, footers, share/social/search widgets, and Elementor boilerplate placeholders.
   - Walks the DOM recursively in a single pass to prevent duplicate nested Elementor text while preserving Markdown headings, bullet lists, Markdown tables, external WCE links, and `<meta>` source dates.
   - Collects both internal HTML links and `.pdf` links (alongside referring anchor text) in the same pass.
3. **PDF Extraction (`PdfScraperService`)**:
   - Downloads permitted WCE PDFs via `java.net.http.HttpClient` with User-Agent, redirects, timeouts, conditional `ETag`/`Last-Modified` headers, bounded size checks (`PDF_MAX_SIZE_MB`, default `25 MB`), and `%PDF-` signature validation.
   - Extracts text page-by-page using Apache PDFBox while preserving page numbers and source dates.
4. **Incremental Caching, Versioning & Chunking**:
   - `ScrapedPageCache` persists HTML & PDF cache entries (`page-cache.json`) with TTL (`PAGE_CACHE_TTL_HOURS=24`), SHA-256 content hashes, and HTTP `ETag`/`Last-Modified`.
   - `DocumentVersionManager` tracks document versions and content hashes (`document-versions.json`).
   - `IngestionService` deduplicates identical content hashes across alias URLs, splits documents via `SmartDocumentSplitter` (strictly capped `<= chunkSize + 200` chars including breadcrumbs, with sentence-boundary splitting, overlap, and table-header replication), reuses existing embeddings for unchanged documents during incremental runs, and atomically swaps `VectorStoreManager` (`embeddings.json`) + `BM25Index`.

---

## Prerequisites

| Tool    | Version |
|---------|---------|
| Java    | 17+     |
| Maven   | 3.9+ (or included `backend/mvnw.cmd`) |
| Node.js | 18+     |
| npm     | 9+      |

---

## Quick Start

### 1. Configure Environment Variables

Copy `.env.example` to `.env` in the repository root and set your keys:

```bash
cp .env.example .env
```

`WceSmartBotApplication` automatically loads `.env` from the repository root (or `backend/.env`) on startup if environment variables are not already exported in your shell.

Required / key environment variables:

| Variable | Default | Description |
|----------|---------|-------------|
| `GEMINI_API_KEY` | *(required for chat)* | Google Gemini API key from Google AI Studio |
| `GEMINI_MODEL` | `gemini-2.5-flash` | Gemini model name |
| `GEMINI_TEMPERATURE` | `0.0` | Sampling temperature |
| `GEMINI_TIMEOUT_SECONDS` | `45` | LLM request timeout |
| `INGESTION_API_KEY` | `changeme` | Secret header `X-Ingest-Key` for `/api/ingest*` |
| `CORS_ORIGINS` | `http://localhost:5173` | Comma-separated allowed frontend origins |
| `VECTOR_STORE_PATH` | `./data/embeddings.json` | Persisted vector store file |
| `CHUNK_SIZE` | `800` | Target chunk size (kept <= 1000 chars for `AllMiniLmL6V2` 256-token window) |
| `CHUNK_OVERLAP` | `100` | Prose overlap characters across splits |
| `RAG_MAX_RESULTS` | `8` | Max reranked chunks passed to Gemini |
| `RAG_MIN_SCORE` | `0.22` | Dense retrieval score floor |
| `RAG_MAX_CHUNKS_PER_SOURCE` | `3` | Max chunks kept per single URL during reranking |
| `INGEST_DEFAULT_CRAWL` | `true` | When `true`, `POST /api/ingest` with `{}` crawls the full site |
| `CRAWL_MAX_PAGES` | `500` | Max HTML pages visited per crawl |
| `CRAWL_MAX_DEPTH` | `5` | Max BFS crawl depth |
| `CRAWL_DELAY_MS` | `250` | Polite delay between HTTP requests |
| `CRAWL_ALLOWED_HOSTS` | `walchandsangli.ac.in,www.walchandsangli.ac.in` | Allowed crawl hostnames |
| `PAGE_CACHE_TTL_HOURS` | `24` | Cache freshness TTL for incremental crawls |
| `PDF_ENABLED` | `true` | Enable PDF discovery and extraction |
| `PDF_MAX_SIZE_MB` | `25` | Max single PDF download size |

### 2. Start the Backend

On Windows PowerShell:

```powershell
cd backend
.\mvnw.cmd spring-boot:run
```

On Linux/macOS:

```bash
cd backend
./mvnw spring-boot:run
```

Backend API starts on **http://localhost:8080**.

### 3. Crawl & Ingest the Complete WCE Website

Full website crawl + HTML & PDF ingestion (first time / full refresh):

```bash
curl -X POST http://localhost:8080/api/ingest/crawl \
  -H "X-Ingest-Key: changeme" \
  -H "Content-Type: application/json" \
  -d "{\"seed\": \"/\", \"maxPages\": 500, \"maxDepth\": 5, \"incremental\": false}"
```

*(Because `INGEST_DEFAULT_CRAWL=true` by default, calling `POST /api/ingest` with `{}` also runs the full site crawl.)*

Incremental refresh (reuses fresh cached HTML/PDFs, sends `ETag`/`Last-Modified` conditional requests for expired entries, and reuses existing vector embeddings for unchanged documents):

```bash
curl -X POST http://localhost:8080/api/ingest/crawl \
  -H "X-Ingest-Key: changeme" \
  -H "Content-Type: application/json" \
  -d "{\"incremental\": true}"
```

Ingest specific WCE URLs only:

```bash
curl -X POST http://localhost:8080/api/ingest \
  -H "X-Ingest-Key: changeme" \
  -H "Content-Type: application/json" \
  -d "{\"urls\": [\"/admissions/fees-as-per-authorities-dte-fra/\", \"/student-careers/career-development-cell/placement-in-wce/\"], \"incremental\": false}"
```

Check ingestion progress / last summary:

```bash
curl http://localhost:8080/api/ingest/status -H "X-Ingest-Key: changeme"
```

### 4. Start the Frontend

```bash
cd frontend
npm install
npm run dev
```

Open **http://localhost:5173**.

---

## API Endpoints

| Method | Endpoint              | Auth | Description |
|--------|-----------------------|------|-------------|
| POST   | `/api/chat`           | Public (rate-limited) | Ask a question with optional conversation `history` |
| GET    | `/api/health`         | Public | Backend status, LLM status, indexed segments/docs, cache count |
| POST   | `/api/feedback`       | Public (rate-limited) | Record `up`/`down` answer feedback to `feedback.jsonl` |
| POST   | `/api/ingest`         | `X-Ingest-Key` | Crawl full site (default) or ingest specified `urls` |
| POST   | `/api/ingest/crawl`   | `X-Ingest-Key` | Crawl from `seed` with `maxPages`, `maxDepth`, `incremental` |
| GET    | `/api/ingest/status`  | `X-Ingest-Key` | Current ingestion lock state and last run summary |

---

## Running Unit Tests

Offline unit & retrieval tests (skips live-network tests `RagRetrievalTest` and `EvaluationTest`):

```powershell
cd backend
.\mvnw.cmd test "-Dtest=!RagRetrievalTest,!EvaluationTest"
```

Frontend production build check:

```powershell
cd frontend
npm run build
```
