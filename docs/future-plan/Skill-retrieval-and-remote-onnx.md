# Skill retrieval: implemented local path and deferred remote retrieval

## Current delivery

The model-facing `searchSkills` and `readSkill` functions share the existing `skills` tool.
Local semantic search is implemented, opt-in and disabled by default. Production startup binds
`SkillSearchImp` to `OnnxEmbeddingService`, tokenizer-aware `RagServiceLive` ingestion and
`InMemoryVectorIndex`. No substring/name-search fallback or startup download exists.

This supersedes the older Binding/Support hierarchy and `AgentFunction[Any]` search proposal.
The three production additions are:

- `model/shared/.../skill/SkillSearch.scala`: strict arguments and canonical hit/result codecs.
- `core/shared/.../skill/SkillSearchTool.scala`: immutable exact-content narrowing and
  `AgentFunction[RunContext]` execution; a small injected query operation is the shared/JVM seam.
- `core/jvm/.../skill/SkillSearchImp.scala`: real RAG construction, immutable source attribution,
  lazy initialization, bounded application-local index ownership and query-local exclusions.

See [RAG setup and limitations](../RAG.md), [configuration](../CONFIG_AGENT_PROVIDER.md), and
[capability/execution rules](../Capabilities_Architecture.md).

## Decisions and invariants

1. One permission decision: allow both skill functions or neither. Explicit function allowlists
   containing exactly one are invalid, even when search is unavailable. Availability is not denial
   of reading. Prefer `tools: [skills]` without a function allowlist. Unknown unrelated IDs still fail.
2. Full immutable `Skill` equality, not name equality, controls narrowing before/after trusted
   wiring and again at execution. Search cannot use contents outside its captured snapshot or the
   concrete reader's readable catalog. Ordinary trusted wiring additions keep their existing semantics.
3. One application-scoped ONNX session and tokenizer are acquired by `ServerApplication.workspace`.
   Failed startup closes its child scope. Embedded `make/load` remain default-disabled and require
   an explicitly prepared capability if enabled; they never leak an implicit scope. Explicit prepared injection
   also opts embedded callers in when the block is omitted/disabled; the prepared implementation's validated
   settings take precedence (no fake paths or mixing config budgets). Workspace still obeys config.enabled.
4. Index only nonblank main instructions and Markdown sections of automatically invocable skills.
   Application metadata, scripts and assets are not corpus sources. Private exact source-ID→SkillRef
   maps and canonical indexed chunks validate returned provenance. IDs are never parsed into paths.
5. Every action receives a fresh active-history `RunContext`, after the previous output append.
   Sequential same-batch read→search sees the load. Exact loaded main/section refs are excluded
   before topK; searches never create `SkillLoaded`. Direct invocation uses
   only its temporary input. Cached tools and credential replacement never retain session exclusions.
6. Content-keyed lazy indexes are shared across equal authorized snapshots in an application-local
   bounded LRU. The key contains full skills, not names or loaded refs. One permit serializes index
   initialization and queries; concurrent initial calls share successful construction. Failed/cancelled
   initialization is not published and later calls retry. Eviction retires ownership; JVM GC reclaims
   vector memory, not deterministic native deallocation. Retired tools rebuild on later use.
7. Defaults: 2,000,000 source characters, 10,000 prepared chunks, 8 resident indexes, 256 model
   tokens, one inference worker, 900/120 chunk/overlap characters, batch size 16, cosine threshold
   0.2, 120s initialization and 30s query deadlines. Excerpt and serialized-JSON output caps are not applied.
   Numeric validation precedes resource acquisition; corpus/chunk overflow is an error, never a partial index.
8. Argument JSON is bounded at 8,192 characters before parsing, query at 1,024 normalized characters,
   limit defaults to 5 and accepts only integers 1–10. Nulls, missing/wrong types, duplicates and extra
   fields fail before backend work. Empty searchable corpora perform no inference.
9. Errors are sanitized typed failures, not empty success. Results use ordinary JSON serialization,
   preserving complete selected passages and escaping without excerpt or serialized-result caps.
10. Native ONNX calls cannot be preempted safely. Caller deadlines bound waiting, not physical native
    execution. The native lifetime gate holds permits until actual work ends, bounds admission to twice
    inference parallelism, cancels queued work and drains accepted work before closing the session.
    Shutdown can therefore wait indefinitely on a stuck native call. No hard shutdown bound is claimed.
11. Scalamode's structural `DefaultBinding` hook now carries its execution requirement; ordinary custom
    implementations use `DefaultBinding[Any]`. The polymorphic `bindDefaultScalamode[R1 <: R]` retains
    new requirements through provided infrastructure and approval guards. Captured-native-read wiring
    builds invocation-local RPC closures, never a cached or empty transcript snapshot.

## Validation and remaining acceptance

Offline tests cover strict codecs, complete uncapped output, authorization and exact-content narrowing, lazy/concurrent
initialization, failure/retry/cancellation/deadlines, LRU retirement, real index exclusion,
same-batch loads and session isolation, credential invalidation, disabled startup, prepared production-path
composition, ordinary correlated search→read invocation, native cancellation/draining, structural Scalamode
integration and shared Scala.js execution. See the implementation acceptance report for exact commands/results.

**Not claimed:** a real-model smoke run or relevance calibration. Model/vocabulary artifacts were not
provisioned for this implementation's offline validation. Operators must provision a reviewed immutable
MiniLM-compatible revision and matching vocabulary/checksums. The 0.2 threshold is provisional; English
MiniLM multilingual quality and real-corpus latency remain unmeasured. No automatic context injection,
index persistence, hot skill refresh, reranker or alternative ranking backend is implemented.

## Deferred: remote Docker retrieval

A remote module alongside the speech deployment remains unimplemented. Sherpa speech models cannot
supply text embeddings. A future adapter must preserve exact corpus authorization, provenance, source
exclusion-before-topK, generation identity, bounded lifecycle and sanitized failure behavior.

No browser endpoint, vector database, index administration route or unauthenticated corpus selector is
part of this delivery. Before implementing remote index/query operations, specify authentication,
idempotency/generation semantics, uncertain rebuild outcomes, concurrency isolation from speech, and
how a remote runtime replaces (rather than duplicates) the local retrieval implementation.
