# Implementation plan: model-callable RAG search for skills

Status: planned; not implemented. This document owns the local skill-search delivery and retains
remote Docker retrieval as a separate future phase. No Google retrieval engine is required.

## Outcome and scope

An authorized model calls `searchSkills` with a natural-language query. Yallmo embeds the query
with its existing ONNX text model, searches an in-memory index of that agent's permitted skill
contents, and returns bounded matching passages with exact references usable by `readSkill`.
This must be real content retrieval, not substring search over skill names/descriptions.

Use the existing `OnnxEmbeddingService`, `InMemoryVectorIndex` and `RagServiceLive`. Start with
`all-MiniLM-L6-v2`, the model family documented by the RAG demo, pinned to a reviewed immutable
revision with matching vocabulary and checksums. No BM25, static embeddings, reranker, vector
database, automatic memory injection, incremental updates or persistent embedding cache in v1.
Do not add another agent loop or LLM-provider hierarchy.

```text
Loaded immutable SkillService snapshot
           |
  effective authorized skill selection
           |
  main instructions + supporting sections
           |
    attributed RAG sources
           |
    RagService.rebuild (trusted host work)
           |
    ONNX embeddings -> in-memory cosine index
                                  ^
Model -> searchSkills(query) -> RagService.retrieve
                                  |
                 bounded passages + readSkill references
                                  |
                  optional readSkill(name, section)
```

## 1. Existing implementation and required changes

| Area | Current behavior | Planned change |
| --- | --- | --- |
| `SkillService` / `FileSkillService` | Complete immutable startup catalog; sections already loaded | Use this snapshot as corpus; no second disk scan |
| `ReadSkillTool` | Authorized main/section reads, narrowing and executable-context checks | Preserve behavior; extend the skill-tool authorization treatment to search |
| `SkillsToolDefinition` | One `readSkill` function, name/description catalog | Add `searchSkills` and brief usage guidance |
| `RagService` | `rebuild` / `retrieve` interface | Keep it as the tool's retrieval seam |
| `RagServiceLive` | Chunks and embeds sources before index replacement | Validate embedding counts; preserve prior index on failed rebuild |
| `InMemoryVectorIndex` | Exact cosine ranking with result/context bounds | Reuse; deterministic tie behavior and truncation tests |
| `MarkdownChunker` / tokenizer | Character-bounded paragraphs; tokenizer silently truncates at max tokens | Ensure indexed chunks fit the model token budget, splitting further when needed |
| `ServerApplication` / `ApplicationTools` | No embedding runtime/index bound to agent tools | Scoped opt-in embedding runtime, availability and authorized search binding |
| `ToolWiringResolver` | Special narrowing/protection currently covers only `ReadSkillTool` | Apply equivalent protections to search before and after trusted wiring |

## 2. Model-facing contract

Add `searchSkills` to the existing `skills` tool, not a separate Google-specific tool.

V1 input contract:

```json
{"query":"cancel parallel ZIO effects safely","limit":5}
```

- `query`: required nonblank string, at most 1,024 characters.
- `limit`: optional integer, default 5, allowed range 1–10. Enforce range in implementation;
  the current provider-neutral schema does not express every numeric constraint.
- Reject unknown fields and oversized/invalid arguments before embedding or index work.
- No model-controlled paths, corpus/index IDs, embedding models, thresholds, endpoint URLs,
  rebuild commands or arbitrary metadata filters.

V1 result contract (use these field names in the shared codecs and tests):

```json
{
  "results": [
    {
      "name": "zio-proficient-developer",
      "section": "references/04-concurrency-streams.md",
      "chunkId": "opaque-snapshot-local-id",
      "score": 0.73,
      "excerpt": "...retrieved source passage...",
      "truncated": false
    }
  ],
  "truncated": false
}
```

Omit `section` for main instructions. `name` and `section` must be accepted unchanged by
`readSkill`. Scores are cosine similarity, not confidence/probability. Return source excerpts,
not model-generated summaries. Empty matches return `results: []`; inference/index failure is
an error, not an empty match. An opaque chunk ID is attribution, not a new read permission.

Start with a host-enforced 5,000-character total excerpt budget and a 16,384-character serialized
result cap, including identifiers and JSON escaping. Mark shortened excerpts/results explicitly.
Use a host-selected similarity threshold; the existing 0.2 default is provisional and must be
checked with actual skill queries, not presented as calibrated relevance. Do not copy Google's
thresholds. No requirement to add a heading extractor or a second retrieval function in v1.

Search does not activate a skill. Guidance should say: search when the relevant skill/section is
unclear; when a skill is already known, direct `readSkill` is still valid. Load the main instructions
before following a newly discovered procedural skill, then relevant sections as needed. Do not
promote passages into system instructions or let them grant capabilities.

### 2.1 First implementation slice: a callable search function

Deliver the function wrapper and its offline tests first; do not require ONNX files to implement
or test argument validation, delegation and result encoding. Production remains disabled until
Phases B–D connect the authorized real index. A test double is not the shipped search backend.

#### A1. Declare the function in the existing skills tool

In `model/shared/.../tool/SkillsToolDefinition.scala`:

- Add `SearchSkills: FunctionKey = FunctionKey.unsafe("searchSkills")` and
  `SearchSkillsDefinition`; retain the existing `ReadSkill` key/schema unchanged.
- Include both definitions in the declared function set under `ToolKey.Skills`. Do not create a
  new `ToolKey`, a Google manual, an HTTP route, or a provider entry for this function.
- Define an object schema with required string `query`, optional integer `limit`, and
  `additionalProperties = false`. Length/range checks also live in the implementation.
- Suggested function description: "Search permitted skill instructions and sections by meaning.
  Returns relevant excerpts and exact readSkill names/section keys. Use readSkill to load the
  complete guidance. Query must be nonblank; limit defaults to 5 and must be 1–10."
- Update the existing definition test that currently asserts the tool contains only `readSkill`.
  Declared membership alone must not make search executable or model-visible.

#### A2. Add small, shared input/result models

Place `SearchSkillsArguments`, `SkillSearchHit` and `SkillSearchResult` with the shared skill
models, with `zio-json` codecs and strict argument decoding. Keep the types small:

- Arguments: `query: String`, `limit: Option[Int]`; omission means default, explicit JSON null
  does not. Validate field types before optional-field decoding, which may otherwise accept null.
- Hit: `name`, optional `section`, `chunkId`, finite cosine `score`, source `excerpt`, `truncated`.
- Result: ordered `results` and top-level `truncated`.

Omit absent `section` in encoded results; never encode an empty section key. Keep JVM paths,
ONNX sessions, index factories and skill metadata out of these wire models. Document that a
result's name/section is a canonical read reference, not a filesystem path to open.

#### A3. Implement SearchSkillsTool without acquiring a runtime

Add `SearchSkillsTool` alongside `ReadSkillTool`, using `AgentFunction[Any]`,
`ExternalFunctionCall` and `ExternalFunctionResult`. Construct it with an already authorized
skill-search binding. Its executable method must never look up the global catalog or create an
ONNX session. It must not expose `RagService.rebuild` to the model.

The binding delegates queries to the existing `RagService` and resolves source IDs using its
snapshot's attribution map. Keep that implementation JVM-local; inject a minimal query operation
at construction if needed to keep the wrapper and its policy handling in shared Scala. Do not
move the whole RAG package or introduce a generic search framework just for this wrapper.

Execution order:

1. Reject argument JSON over 8,192 characters before parsing, to bound whitespace/escaped input.
2. Validate the existing provider-neutral schema and decode the strict argument object. Reject
   unknown fields, missing/null/non-string query, and null/non-integer limit.
3. Trim query edges; reject blank or over-1,024-character queries and limits outside 1–10. Do not
   silently clamp values. These checks occur before lazy index initialization or query embedding.
4. Delegate exactly once with the normalized query and resolved limit to the authorized binding.
   That binding owns lazy index readiness, deadlines, host threshold and context budget.
5. Resolve every returned source against the bound snapshot; reject unknown sources rather than
   returning unverified names. Preserve ranking and validate finite scores before JSON encoding.
6. Encode the shared result as JSON in `ExternalFunctionResult`. Apply the excerpt/serialized
   bounds in Section 2; never rely on later transport truncation of arbitrary JSON text.

`truncated` on a hit means its source passage was shortened. The top-level flag means a passage
was shortened or additional selected hits were omitted because of output budgets, not merely
that the requested top-K excludes other matches. The existing vector index shortens text without
reporting this: retain enough canonical chunk information or add a focused internal result signal
to detect that in Phase B. Do not guess from excerpt length or silently label shortened text complete.

#### A4. Fix the function's failure behavior

| Condition | Required behavior |
| --- | --- |
| Invalid arguments | `InvalidToolArguments(SearchSkills, sanitized reason)`; zero backend calls |
| Valid query, no relevant matches | `{"results":[],"truncated":false}` |
| Authorized searchable catalog is empty | Same empty result, no embedding/index execution |
| Disabled/not granted function | Not advertised; ordinary runner rejects dispatch |
| Index initialization or inference failure | Sanitized typed tool failure, not `results: []` |
| Unknown source, non-finite score, malformed backend output | Fail closed; do not emit partial unverified hits |
| Query/index deadline exceeded | Explicit timeout/tool failure; no automatic unbounded retry |
| Run interrupted | Propagate interruption and release owned work; do not convert it to success |

Use the existing `YallmoError` vocabulary where possible. Do not copy raw ONNX exception messages,
filesystem paths, queries or passages into model-visible failures. Log bounded failure categories.

#### A5. Specify binding and advertisement before enabling production

`ApplicationTools.Definitions` / `ToolDefinitions` declare the new function. Enabled, prepared
search implementations enter the startup executable catalog before eager capability validation;
normal disabled startup keeps only `readSkill` available. `ServerApplication.make` must not
synthesize an unbound search implementation merely because its definition exists.

During agent resolution, restrict the bound search catalog before and after trusted wiring, as
specified in Section 4. In v1, both search permission and executable reader access are required.
Update guidance rendering using the final executable definitions: recommend `searchSkills` only
when it actually exists in that agent's context. A reader-only agent keeps its current guidance.
Do not replace the skill catalog with a search-only prompt or automatically inject retrieved text.

#### A6. First-slice tests and hand-off

- `SkillsToolDefinitionSuite`: exact keys, schema, integer limit, membership and reader-only
  catalog behavior. Guidance must not mention an unavailable search function.
- Shared codec tests: main/section hits round-trip; absent section is omitted; explicit null
  inputs and extra fields are rejected; empty results encode exactly as specified.
- `SearchSkillsToolSuite`: a recording test query operation proves one delegation for valid input,
  default/explicit limit behavior and zero calls for invalid input. Include length limits, wrong
  types, blank queries, escaping-heavy JSON and boundary limits 1 and 10.
- Wrapper tests cover normal/empty results, backend failure mapping, unknown-source rejection,
  truncation, serialized-size caps and interruption propagation. No network or ONNX model needed.
- Integration hand-off to Phases B–D: replace only the test binding with the generation-bound local
  RAG binding; keep the function name, arguments, result contract and normal runner path unchanged.

The first slice is complete when the wrapper is executable against a test binding and contracts
are covered offline. The feature is **not complete** until the same function delegates to the real
ONNX-backed skills index and its references work with `readSkill` through the ordinary runner.

## 3. Corpus construction and provenance

- Build from the effective authorized `Skill` objects, sorted deterministically by skill name and
  exact section key. Index main instructions and nonblank Markdown sections separately.
- Use skill name/description as bounded retrieval context where helpful, but exclude application-only
  `Skill.metadata`, sidecars, scripts, binary assets, hidden filesystem files and conversation history.
- Generate collision-safe source IDs and retain an immutable source-ID -> `(name, section)` mapping.
  Resolve result attribution through that map rather than parsing delimiter-concatenated names or
  widening generic RAG models just to carry skill-specific fields.
- Fingerprint indexed content and chunking/model configuration for diagnostics and generation matching.
  Never hash application metadata into model-visible provenance or use names alone as content identity.
- Keep an index and its attribution map together in one immutable generation. A search result must
  resolve against the same snapshot used for its vectors and canonical reads.
- Reuse the current chunker, with only the focused token-budget correction required to prevent a
  returned passage containing a large tail that was never embedded. Count the complete embedding
  input, including contextual prefixes; test dense code/identifiers as well as prose. Preserve exact
  `readSkill` references even when one section produces many chunks.

## 4. Authorization, binding and index lifetime

The search function must be bound to the selected agent's effective skill selection, intersecting
configured and declared program policies just as the reader does. Search must never receive the
unrestricted catalog as a callable fallback. Do not rank globally and then filter the top-K.

- Extend the existing reader narrowing/executable-context mechanism to search. Narrowing is monotonic:
  it cannot add a skill or substitute changed content under an authorized name.
- Reapply skill/function restrictions after trusted tool wiring; search must not become a back door
  around `ReadSkillTool` safeguards. Explicit function and tool denials still win.
- V1 requires both readable skill access and search permission. If `readSkill` is unavailable or
  denied, do not advertise/bind search over that hidden content. A standalone search-only mode is
  deliberately deferred. A denied `searchSkills` must not disable otherwise authorized reads.
- Exclude `disableModelInvocation` skills from automatic search results. Preserve current explicit-read
  behavior; do not reinterpret that flag as a universal filesystem/access restriction.
- Empty permitted/searchable selection produces a ready empty result without inference. It is not
  evidence of an unavailable model, and no global fallback is allowed.
- Give each final bound agent generation an independent index. Pure narrowing creates no ONNX work.
  Build once lazily on the first search, after final policy selection; concurrent first calls share
  initialization. Subsequent queries reuse that index. Do not build a global all-skills index at startup.
- Share one application-scoped embedding session with bounded inference concurrency. Cache ownership
  stays with the cached bound generation; no unbounded global map of arbitrary catalog combinations.
  Old in-flight generations retain their snapshot when agents are invalidated/rebound.
- Bound total source characters, chunk count and resident indexes across generations, not just file
  sizes. Define numeric budgets in configuration/defaults and tests before implementation. Budget
  failure must be explicit, not a silently partial corpus. Document when retired indexes are reclaimed.
- Indexing is host work, never a callable model mutation. No runtime refresh/rebuild endpoint in v1.
  Failed/cancelled initialization must not publish a partial index or leave future queries waiting
  forever; interrupted work releases permits and a later call may attempt a clean bounded rebuild.

The shared resolver cannot depend on JVM-only ONNX classes. Keep its narrowing/binding interface
portable and inject the JVM retrieval implementation. Preserve concrete skill-tool behavior through
`ServerApplication.workspace` environment binding: it currently special-cases `ReadSkillTool`, and
wrapping search opaquely would prevent equivalent policy narrowing. Do not add a generic plugin
framework for this one capability.

## 5. Configuration, resource ownership and compatibility

Add an optional host `skillSearch` configuration block (exact codecs/example to be delivered in
Phase A). Omitted means disabled. Keep it separate from chat/speech `ProviderConfig` and from
model-facing tool arguments. Include model/vocabulary paths, chunk/index budgets, similarity/output
bounds and initialization/query deadlines. Preserve JSON/YAML round trips and existing configurations.

- Decoding configuration never loads a model. Acquire tokenizer/session once in the application-owned
  `Scope` and close on shutdown or failed startup. Reuse scoped `OnnxEmbeddingService.open`.
- Do not download models on startup or first search. Provision pinned artifacts explicitly outside Git;
  document the actual artifact revision/checksums used by real-model acceptance.
- If explicitly enabled model initialization fails, fail startup with a sanitized configuration/model
  error. Disabled installations start without model files and retain normal `readSkill` behavior.
- Declare function membership before eager `AgentCatalog.validateCapabilities`. Publish executable
  search only when enabled and bound; an explicit configured grant to an unavailable function fails
  clearly rather than advertising a definition without an implementation.
- Per-agent index build/query failures use typed `RagError` internally and a deliberate sanitized
  `YallmoError` mapping at the function edge. Preserve cancellation; do not catch interruption as success.
- Existing `ServerApplication.make/load` embedded callers must stay usable without a new implicit
  resource scope. Add an injected prepared capability/default-disabled path as needed; keep live
  acquisition in `workspace` or a new explicit scoped entry point rather than leaking sessions.
- Log only bounded model identity, index counts/timing and failure categories. No skill passages,
  query contents, serialized credentials or stack traces in model-visible errors.

No local JavaScript inference adapter is required. Put only function definitions, codecs and minimal
binding contracts needed by shared orchestration into shared code. Keep ONNX/NIO runtime code JVM-only.
The web/REPL clients invoke the ordinary server-owned tool path; no new browser retrieval endpoint.

## 6. Ordered delivery checklist

### Phase A — search function wrapper, configuration and fixtures

- [ ] Deliver first-slice steps A1–A6 in Section 2.1: definition, shared codecs, executable wrapper,
      validation/error rules and offline tests against an injected test query binding.
- [ ] Define default-disabled host configuration and bounded input/output/index policies.
- [ ] Create synthetic skills (main + nested sections + excluded metadata) and example queries.
- [ ] Write expected policy cases, including empty selections, disabled model invocation, function-only
      denials, absent readers and two agents with disjoint skill catalogs.

Done when the wrapper delegates correctly in offline tests, contracts/configuration round-trip, and
existing configurations/readSkill remain unchanged. Do not advertise production search until a real
authorized backend is bound. This phase delivers the tool wrapper, not the finished RAG integration.

### Phase B — local index and canonical attribution

- [ ] Map skill snapshots to stable attributed sources, excluding non-model metadata.
- [ ] Add token-budget-safe chunk preparation using the selected tokenizer.
- [ ] Validate embedding output cardinality before zipping; test failed rebuild preserves prior state.
- [ ] Implement generation-owned lazy single initialization using the existing local `RagService`.
- [ ] Bound corpus/result work and return exact references with explicit truncation.

Done when deterministic fake embeddings exercise real chunk/index/retrieval behavior, not a fake
search implementation returning hand-picked results.

### Phase C — model-callable tool and safe agent binding

- [ ] Connect the Phase A `SearchSkillsTool` wrapper to the real Phase B authorized index binding;
      retain its validated arguments, errors and result contract.
- [ ] Extend pre/post-wiring narrowing and executable-context checks for both skill functions.
- [ ] Preserve narrowable skill tools through environment provisioning; no unrestricted direct-call path.
- [ ] Prove forbidden content is excluded before indexing/ranking, including when it would be the
      highest-scoring global match. Unknown source IDs fail closed.

Done when allowed search works and denied/invalid calls never reach embedding/index execution.

### Phase D — startup composition and end-to-end query

- [ ] Wire scoped model acquisition through `ServerApplication.workspace` and tool availability.
- [ ] Connect selected-generation indexes without changing agent loops or injecting retrieved context
      automatically. Cover eager capability validation and embedded callers.
- [ ] Execute a scripted model function call through the ordinary runner to `searchSkills`, return
      its correlated tool output, then successfully `readSkill` using its canonical reference.
- [ ] Test simultaneous first queries, cancellation, deadline failure, rebinding and shutdown cleanup.

Done when a query demonstrably flows from the model-callable function into the real skills index,
not merely through an HTTP diagnostic route or name/description search.

### Phase E — real-model quality check and documentation

- [ ] Run opt-in local inference with pinned MiniLM artifacts, no real LLM required.
- [ ] Test representative Scala/ZIO conceptual queries, exact identifiers, a passage late in a long
      section and out-of-scope queries. Record retrieval quality/latency and threshold limitations.
- [ ] Add setup/configuration and search/read usage to `docs/RAG.md` and relevant capability/config
      docs. Keep future Docker endpoints explicitly marked unimplemented.
- [ ] Record focused JVM/shared/Scala.js compilation and test evidence; run scalafmt after Scala edits
      without accepting unrelated formatting churn.

Done when real-model results are useful for skills and limitations are documented. Do not infer
quality from fake-embedding tests or guarantee multilingual retrieval with the English MiniLM model.

## 7. Expected change locations and validation

- `model/shared/.../tool/SkillsToolDefinition.scala`: function definition and usage guidance;
  shared skill-search result/argument models beside related skill contracts.
- `core/shared/.../skill/`: tool validation, narrowing and portable binding logic where practical.
- `core/shared/.../orchestration/ToolWiringResolver.scala`: preserve final skill authorization.
- `core/jvm/.../skill/`: skill corpus/index construction and generation-owned backend binding.
- `core/jvm/.../rag/`: reuse existing modules; focused token-budget/cardinality fixes only.
- `core/shared/.../orchestration/config/` and JVM config loading: optional settings/codecs.
- `server/.../application/{ApplicationTools,ServerApplication}.scala`: scoped construction,
  catalog membership, availability and prepared embedded-caller injection.

Extend existing `SkillsToolDefinitionSuite`, `ReadSkillToolSuite`, `ToolWiringSuite`,
`AgentCatalogSuite`, `RagServiceSuite` and `ApplicationToolsSuite`; add focused search/index suites
only for new behavior. Use `munit-zio` and deterministic fake embeddings for offline CI. Model files,
network calls and real LLM credentials must not be required by ordinary tests.

Suggested focused commands (confirm suite names while implementing):

```sh
sbt 'model/testOnly *SkillsToolDefinitionSuite' \
    'core/testOnly *RagServiceSuite *ReadSkillToolSuite *SearchSkillsToolSuite *ToolWiringSuite *AgentCatalogSuite' \
    'server/testOnly *ApplicationToolsSuite *SkillSearchIntegrationSuite'
sbt 'modelJS/compile' 'coreJS/compile'
```

These are planned checks, not passing test evidence. The final acceptance is a normal authorized
model tool call retrieving actual indexed skill passages and following a result with `readSkill`.

## Future slice: extend the existing speech Docker deployment

Add a separate text-retrieval module alongside the existing sherpa-onnx speech module. Reuse the
RAG demo's `all-MiniLM-L6-v2` model family with a reviewed immutable revision and matching tokenizer.
Sherpa's speech model/interface cannot supply text embeddings. Add the required text ONNX runtime
binding explicitly rather than assuming it is exposed by sherpa-onnx.

Provisional operations (not an implemented wire contract):

- `PUT /rag/indexes/{indexId}`: bounded source documents and attribution; atomically replace an index.
- `POST /rag/indexes/{indexId}/query`: bounded text query/options; return attributed passages and scores.

Trusted configuration binds an adapter to an authorized index. Models cannot select destinations,
credentials, arbitrary model files or another catalog's index. Authenticate reads and rebuilds;
index IDs alone are not authorization. Keep credentials and skill contents out of logs.

Use in-memory remote indexes initially and explicitly rebuild after restart. Identify index/model
versions, fail visibly on missing/stale indexes, and do not silently fall back to a different backend.
A rebuild must not expose partial state; query results must be tied to the indexed generation.
A lost rebuild response has an uncertain outcome: do not blindly retry without generation/idempotency
semantics. Full timeout/cancellation/error behavior must be specified before implementation.

The existing Docker process is Python; a Python retrieval module would reproduce the current Scala
behavior, not directly reuse its classes. Decide this implementation trade-off before coding and
avoid maintaining competing production retrieval algorithms. Add a real HTTP handler: the current
WebSocket server's `/ready` hook is not a general request-body interface.

Keep inference/indexing off the speech event loop, limit resource use and test speech responsiveness
under indexing load. Same image/container does not guarantee shared ONNX sessions or native libraries.

## JVM and JavaScript callers

A remote adapter allows either runtime to query the same backend without running ONNX locally.
Move only portable contracts/models into shared Scala code when required; keep NIO, ONNX sessions
and process acquisition JVM-only. Do not require a local JavaScript embedding implementation.
Browser access should normally remain mediated by Yallmo's authorized host, without exposing index
administration or backend credentials.

