## 🔒 fix(secrets): agent grants at resolution time, part 2 of 3 — LLM pipeline, RAG and ingestion call sites (#1179) (2026-12-06)

**Repo:** EDDI (`fix/secret-grants-2`, part 2 of the split of PR #1463)

### What part 2 contains

- **Every call site in the LLM pipeline states its access.** `LlmTask`, `CascadingModelExecutor`, `GuardrailModelClient`, `ToolLoopRunner` / `ToolResponseTruncator`, `ConversationSummarizer`, `SummarizationService`, `WebSearchTool`, the MCP and A2A providers and managers, `RagContextProvider`, `McpCallsTask`, the parser's semantic fallback, `ConversationTitleService`, `DreamService`, `LessonConsolidationService` and the group summaries. The caches that hold a client built from a secret (chat and embedding models, vector stores, MCP, A2A) check the grant before their lookup. Knowledge-base ingestion, inspection and re-embedding run for no agent. `SecretCapture` resolves for the caller's access.
- **Part 1's transitional overloads are gone**: nothing calls `SecretResolver.resolveValue(String)`, `resolveSecrets(Map)` or `ConnectionResolver.resolve` / `resolveForDiscovery` without an access any more.

### Merge with `main`

#1463 conflicted with `main` in 13 files, mostly #1489's vector-space work. Both behaviours are kept:

- `EmbeddingStoreFactory` keeps #1489's read and write lookups (`ABSENT_TABLE`, the column-size cache, the table-missing wrapper) on #1463's grant check and `${vars:…}`-expanded cache key; every key #1489 builds for an eviction uses the same expanded parameters, so it still hits its entry. The pgvector helpers #1489 added resolve the store credential for an access: catalogue reads (does the table exist, its column size, other rows) outside agent grants, since they hand nothing out and their callers check the store grant; vector removal and the table drop of a re-embed for no agent, like ingestion.
- `EmbeddingModelFactory` keeps #1489's vector space per model next to #1463's grant binding. `RagIngestionService` keeps #1489's `Embedder` and re-reads the store grant against its binding right before the write. `IngestionPipeline`, `KnowledgeBaseInspector`, `RagContextProvider` and `RestRagIngestion` run #1489's vector-space checks and fixed client messages alongside #1463's grant checks and 403s. A grant refusal keeps its own message in an ingestion run's report and an upload's status (#1489 replaced both with a fixed sentence; the grant's sentence names no secret value and says what to fix). `LlmTask` keeps `main`'s streamed re-ask recovery and live answers with the agent-scoped streaming model and the refusal capture on the resume path.
- `KnowledgeBaseReembedService` (new on `main`) looks up its probe model and stores with the ingestion access. #1489's tests stub the new signatures.
