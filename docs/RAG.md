# Yallmo local RAG

`yallmo` is a JVM-only local RAG library. It provides ZIO capabilities for tokenization, ONNX embedding inference, vector indexing, and source-attributed retrieval. The first index is an exact in-memory cosine index for small lore corpora and is rebuilt for each process.

## ONNX demo

The demo expects a BERT-compatible sentence-transformer ONNX model whose first output is `last_hidden_state`, plus its matching `vocab.txt`. The included tokenizer supports the WordPiece vocabulary used by the English `all-MiniLM-L6-v2` model.

Download model artifacts outside version control (the `target/` directory is suitable). For reproducible deployments, use a reviewed immutable model revision and verify its checksum rather than `main`.

```bash
: "${MODEL_REVISION:?Set a reviewed immutable all-MiniLM-L6-v2 revision and verify artifact checksums}"
mkdir -p target/yallmo-demo/all-MiniLM-L6-v2
curl -L -o target/yallmo-demo/all-MiniLM-L6-v2/model.onnx \
  "https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/${MODEL_REVISION}/onnx/model.onnx"
curl -L -o target/yallmo-demo/all-MiniLM-L6-v2/vocab.txt \
  "https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/${MODEL_REVISION}/vocab.txt"

sbt 'core/runMain fmgp.yallmo.rag.RagMainDemo --model target/yallmo-demo/all-MiniLM-L6-v2/model.onnx --vocab target/yallmo-demo/all-MiniLM-L6-v2/vocab.txt --query "What does Norse mythology say about ravens and Odin?"'
```

The default source directory is `data/lores`; override it with `--source <directory>`. Top-level Markdown files are ingested, excluding a directory `README.md`. The former `data/rag-demo` smoke-test corpus is not included in this checkout; supply your own source directory.

The standalone demo does not itself register an agent capability or context extension. The opt-in skills integration below uses the same retrieval implementation.

Neither the demo nor skill search persists embeddings. Skills use an immutable startup corpus and explicit tool authorization; changing skill files requires restart.

## Model-callable skill search

The server can expose semantic `searchSkills` alongside `readSkill` under the existing `skills` tool.
This is separate from the standalone lore demo above. It indexes only the selected agent's authorized
immutable skill main instructions and Markdown sections; application metadata and assets are excluded.
Search returns excerpts and exact `name`/optional `section` references, not loaded instructions. Follow a
hit with `readSkill`; when a skill is already known, reading it directly remains valid.

Omitting `skillSearch` disables inference and leaves `readSkill` available. To enable it, explicitly provision
matching BERT-compatible ONNX and vocabulary files from a reviewed immutable model revision; verify both
checksums outside Yallmo. Paths are relative to the server process, not the configuration file. Startup and
search never download files. No real-model artifact revision or quality result is claimed by the offline tests.

```yaml
skillSearch:
  enabled: true
  modelPath: /opt/models/reviewed-minilm/model.onnx
  vocabularyPath: /opt/models/reviewed-minilm/vocab.txt
  maxTokens: 256
  inferenceParallelism: 1
  maxCorpusCharacters: 2000000
  maxChunks: 10000
  maxResidentIndexes: 8
  chunkCharacters: 900
  overlapCharacters: 120
  embeddingBatchSize: 16
  minScore: 0.2
  initializationTimeoutSeconds: 120
  queryTimeoutSeconds: 30
```

The 0.2 cosine threshold is provisional, not calibrated confidence. Query input is strict
`{"query":"cancel parallel ZIO effects safely","limit":5}` (limit 1–10, query at most 1,024 characters).
The result is `{"results":[{"name":"...","section":"...","chunkId":"...","score":0.73,
"excerpt":"...","truncated":false}],"truncated":false}`; absent section is omitted. Invalid calls do no
index/inference work. Empty matches/corpora are successful empty results; runtime/provenance/budget failures
are sanitized typed errors. Skill search returns complete selected passages without excerpt or serialized-JSON
output caps. The requested hit count, query validation, corpus/chunk limits and runtime deadlines still apply;
larger passages can therefore produce larger tool results.

Permissions select both skill operations or neither. Prefer `capabilities.tools: [skills]`; if there is an
explicit function allowlist, include **both** `readSkill` and `searchSkills` or neither. A list containing only
one fails with migration instructions even when the search backend is disabled. Neither function can enable
a disabled skills group. Catalog guidance mentions search only when a concrete executable search survives
resolution. No skill is automatically injected or marked loaded by searching.

### Lifetime and performance limitations

`ServerApplication.workspace` acquires one shared tokenizer/session under its scope. Bad enabled models fail
startup. Embedded `make/load` do not implicitly acquire resources: keep the default disabled or inject a
prepared `SkillSearchImp` whose scope outlives the application. Explicit prepared injection is an embedded-host
opt-in to search availability even when `skillSearch` is omitted/disabled. Its own validated settings take precedence;
`make` does not mix in configured budgets or require fake model/vocabulary paths for a runtime already acquired.
Normal `workspace` startup always obeys `skillSearch.enabled`, acquiring/injecting nothing when disabled.
Declarative file loading still validates the configured block without creating resources. Agent permissions,
exact-content narrowing, the paired-function invariant and executable-reader requirement apply to both paths.

Indexes initialize lazily after final content narrowing. An application-local full-content-keyed LRU bounds
resident indexes, shared across equal authorized snapshots. One permit serializes initialization and queries;
this conservative first version trades throughput for strict ownership and simple interruption/retry behavior.
Eviction drops ownership and GC reclaims vectors; it does not promise immediate heap release. Old bound tools
rebuild their immutable snapshot after eviction. Loaded skill refs are query-local exclusions before topK;
exclusions never rebuild an index or leak between sessions.

Caller deadlines stop waiting, but cannot forcibly stop native ONNX computation. Native admission is bounded
to twice inference parallelism (one running plus one waiting slot per worker). Timed-out work retains actual
inference capacity until completion; cancelled queued work does not infer. Shutdown stops new admission,
cancels pending work and waits for accepted native work before closing the session, potentially indefinitely
if native inference is stuck. There is no hard native-preemption or bounded-shutdown guarantee.
