# Plan: persist model usage, then add cache diagnostics and UI

**Status:** Phase 1 implemented and accepted in the working tree after independent review, correction regressions, and parent-run fixture acceptance. JVM/JS validation passed within the documented scope; this is not clean full-repository or live-provider certification. Phases 2–6 remain proposed/unimplemented.
**Priority:** persist provider-reported `input_tokens`, `cached_tokens`, and `output_tokens` before implementing calculations or UI.
**Behavior/UI reference:** [OpenAI prompt cache and usage](OPENAI_PROMPT_CACHE_AND_USAGE.md).

## Goal and non-goals

Preserve provider-reported usage on stored messages first, followed by shared calculations, a Pi-like footer, and a session details view for connected terminal/web clients. This is best-effort recorded-response accounting, not an exact billing ledger.

Initial scope: configured native model turns through the ChatGPT Codex Responses and OpenAI-compatible Chat Completions paths, including session submissions, sessionless branches, and configured single-message native invocations. Preserve usage for both text and function-call-only responses. Explicitly identify calls outside this initial coverage, including legacy prompt-only inference, transcription, and System One; do not imply all model activity is accounted for. Tool-only invocations do not create model usage.

User-approved simplifications: record only after receiving a response; attach optional inference metadata to the outer `Message`, outside hashed `MessageData`; log usage when no message is stored; accept loss on crashes or persistence failure. No durable attempt-start records, separate usage store, raw usage copy, or persisted availability/validation diagnostics. Carry per-execution/request correlation now; session attribution, aggregation, and isolation rules are later work.

Not part of the initial delivery: exact crash accounting, cache warming, changing prompt construction, automatic cache-retention policy, a billing integration, provider rate-limit dashboards, or rewriting conversation history. A usage dashboard must not issue extra model requests to obtain measurements.

## 1. Verified pre-Phase-1 starting point

The provider subsystem owns wire parsing; the orchestrator owns conversation/storage operations. The runner executes an agent's program and functions; it does not own storage. See the [Yallmo glossary](../yallmo-storage/skills/yallmo-glossary/yallmo-glossary.md) and current source contracts.

| Existing file | Behavior before Phase 1 |
| --- | --- |
| `core/jvm/src/main/scala/fmgp/yallmo/provider/openai/OpenAiCodexClient.scala` | Buffers SSE, prefers the terminal response, parses output/status/ID, but discards `usage`. The private `OpenAiCodexResponse` has no usage field. |
| `core/jvm/src/main/scala/fmgp/yallmo/provider/openai/OpenAiCodexTurnMapper.scala` | Maps native response items into `AgentTurnResponse`, without usage. |
| `core/jvm/src/main/scala/fmgp/yallmo/provider/openai/ChatGPTAgent.scala` | Creates a diagnostic turn ID and performs request/response mapping around the provider call. |
| `core/jvm/src/main/scala/fmgp/yallmo/provider/oai/OAIChatCompletionsMapper.scala` | Parses response choices/tool calls/ID but discards `usage`; maps to `AgentTurnResponse`. |
| `core/jvm/src/main/scala/fmgp/yallmo/provider/oai/OAILlmProvider.scala` | Defines the private `OAIResponse` without usage. |
| `core/jvm/src/main/scala/fmgp/yallmo/provider/oai/OAIAgent.scala` | Performs Chat Completions calls and mapped native turns. |
| `model/shared/src/main/scala/fmgp/yallmo/model/llm/Turn.scala` | `AgentTurnResponse` contains output, stop reason, and optional response ID only. |
| `core/shared/src/main/scala/fmgp/yallmo/orchestration/NativeFunctionAgent.scala` | Converts native responses into decisions; can reject a response after the provider has already performed inference. |
| `core/shared/src/main/scala/fmgp/yallmo/orchestration/AgentRunner.scala` | Loops over model turns and function execution using orchestrator-supplied managed history. |
| `core/jvm/src/main/scala/fmgp/yallmo/orchestration/OrchestratorLive.scala` | Owns accepted execution and persistence; publication may fail independently of generated work. |
| `model/shared/src/main/scala/fmgp/yallmo/model/Message.scala` | `Message(id, data)` has no inference metadata; its ID is calculated from `MessageData` only. |
| `model/shared/src/main/scala/fmgp/yallmo/orchestration/Storage.scala` | Stores immutable messages, session pointers, and blobs; its filesystem adapter currently persists message data only, not outer inference metadata. |
| `model/shared/src/main/scala/fmgp/yallmo/orchestration/EventUpdate.scala` | Projects message/session observations, not model usage. |
| `repl/src/main/scala/fmgp/yallmo/repl/grammar/ReplCommand.scala` | Session operations are list/resume, not a Pi-style detailed report. |
| `repl/src/main/scala/fmgp/yallmo/repl/terminal/TerminalStatusLayout.scala` | Provides a display-width-bounded status line with agent/provider/model metadata. |

Before Phase 1, provider test fixtures already included usage without asserting its retention:

- `core/jvm/src/test/scala/fmgp/llm/provider/openai/OpenAiCodexSuite.scala`
- `core/jvm/src/test/scala/fmgp/llm/provider/oai/OAISuite.scala`

This is not just a missing footer: the underlying measurements currently disappear before durable storage.

## 2. Data design

### Preserve source semantics

Introduce the following shared typed model for **one model response/request**, not an execution or session total:

```scala
final case class ModelUsage(
    inputTokens: Option[Long] = None,
    cachedInputTokens: Option[Long] = None,
    outputTokens: Option[Long] = None,
    cacheWriteTokens: Option[Long] = None,
    cacheWrite30mTokens: Option[Long] = None,
    cacheWrite12hTokens: Option[Long] = None,
    reasoningOutputTokens: Option[Long] = None,
    reportedTotalTokens: Option[Long] = None
) derives JsonCodec
```

There is no `availability`, `validationIssues`, or `rawUsage` field. Store normalized reported counters only; do not duplicate them as raw JSON or store derived totals/ratios.

| Proposed field | Source / rule |
| --- | --- |
| `inputTokens` | Inclusive total input: Responses `input_tokens`, Chat Completions `prompt_tokens`. |
| `cachedInputTokens` | `input_tokens_details.cached_tokens` or `prompt_tokens_details.cached_tokens`. |
| `outputTokens` | Responses `output_tokens`, Chat Completions `completion_tokens`. |
| `cacheWriteTokens` | Optional reported write count. |
| `cacheWrite30mTokens`, `cacheWrite12hTokens` | Optional Responses write-tier details. |
| `reasoningOutputTokens` | Optional reasoning subset, already included in output. |
| `reportedTotalTokens` | Optional provider total, retained for reconciliation; never filled from our calculation. |

Use nonnegative integral `Long` counts and explicit optionality; an absent field is not zero. Missing cache-write details must not prevent the three core fields from being stored. The documented wire schema is richer than the minimum feature needs, so preserve optional details from the beginning where supplied.

Validate during parsing, not by persisting diagnostic state. Omit fractional/negative/out-of-range counters and log safe field-level diagnostics; do not fail a valid assistant reply because accounting fields are invalid. Check `cached <= input`, known write/read buckets, reasoning subsets, and reported total consistency without silently repairing provider facts. Omit invalid subset fields while retaining independent valid counters. A well-formed reported total that disagrees with input plus output can be retained as a provider fact and logged, but must not replace the calculated total. Unrecognized wire fields are ignored in this slice, not copied into storage.

`inputTokens` is **not** Pi's ordinary uncached `usage.input`. No code should sum `inputTokens + cachedInputTokens` as total input.

### Optional inference metadata on `Message`

Keep accounting outside `MessageData` and `MessagePayload`, but attach it to the outer message envelope:

```scala
final case class Message(
    id: MessageId,
    data: MessageData,
    inference: Option[InferenceMetadata] = None
) extends MessageMaybe

final case class InferenceMetadata(
    requestId: RequestId,
    executionId: ExecutionId,
    providerId: Option[ProviderId],
    model: String,
    usage: Option[ModelUsage]
)
```

These shapes are now implemented in the shared model. `RequestId` identifies one actual model call; allocate it in memory before dispatch, and allocate a different ID for every retry that really calls the provider. `ExecutionId` groups calls from one agent-program execution, not a whole session. `ProviderId` identifies the configured Yallmo provider connection, not an external company, credential, or endpoint URL; it is optional when no configuration identity is available. Model usage is optional even when inference metadata exists: `usage = None` means no usable counters were reported. Individual absent counters remain unknown; `Some(0L)` is measured zero.

Providers normalize usage and return request-local metadata; they never receive arbitrary storage access. Carry immutable execution/request context explicitly through configured native calls, not cached mutable "current session" state. This is correlation plumbing, not Phase 1 session accounting/isolation machinery.

**Attach metadata once per response.** User messages and function results normally have `inference = None`. If a response produces several messages, attach the metadata to the first generated message in provider output order, including a reasoning or function-call message when there is no assistant text; leave the other messages without it. Later totals sum unique `requestId` records, not every message indiscriminately. Copying/rebasing content is not another inference; do not mint new request identities for it or duplicate charges.

### Storage and failure policy

Use the existing storage root and message store: with `--storage ./yallmo-storage`, inference metadata is persisted alongside its owning message in `./yallmo-storage/objects.jsonl`. Extend the message artifact envelope with optional `inference` **outside** its hashed `value: MessageData`. Keep `MessageId = hash(MessageData)`, parent links, and provider-visible payloads unchanged. Existing records without metadata remain readable. Update file-backed/in-memory storage and message serialization/projection paths together so outer metadata is not silently discarded. No `usage/` directory, `usage.jsonl`, or separate ledger is required.

Extract usage as soon as the response envelope or terminal SSE response is available, **before output/status validation** can reject it. For accepted output, carry the metadata to ordinary orchestrator-owned message persistence. For failed/rejected responses or other cases with no stored owning message, log the known normalized usage and safe request/execution correlation only; do not fabricate conversation messages or persist standalone usage records in this slice. Submission completion also logs metadata from the remaining unconfirmed journal suffix when an earlier write prevented the owning message from being attempted. These diagnostic logs can repeat a request already logged on a failed write; they are not a summable usage ledger. Do not log full bodies, prompts, credentials, or opaque reasoning for accounting.

No attempt-start record is written. A crash, interruption, transport failure, or failed message write may leave no durable usage record, and this loss is explicitly accepted. Missing records do not mean free inference. Log accounting failures safely; do not block dispatch merely because accounting is unavailable, reject a valid answer solely because its accounting failed, or retry inference to repair accounting. Existing conversation-persistence behavior is otherwise unchanged. A stored message remains inspectable even if its session-head publication fails, but there is no independent durability guarantee for usage.

### Later session accounting

Phase 1 retains request/execution identities, not a complete record of attempted calls. Session scope, fork attribution, ordering across executions, context-lineage/reset tracking, and session isolation rules must be designed before scoped summaries/cache diagnostics are delivered. Do not imply those can always be reconstructed from current message ancestry or that failed/log-only calls survive restart. A fork can share stored metadata without incurring the original charge again.

## 3. Ordered implementation slices

### Phase 1 — capture and store usage (first deliverable)

- [x] Add the simplified shared `ModelUsage`, inference metadata, request/execution identities, and JSON codecs. Preserve unknown versus zero; omit raw JSON, availability enums, and persisted validation issues.
- [x] Extract `usage` from Codex's terminal SSE response exactly once, independently of status/output validation. Preserve the existing terminal-snapshot preference and incomplete-response handling; never sum delta snapshots as separate requests.
- [x] Extract Chat Completions `usage` before choices/tool-call validation and normalize names without assuming every compatible backend reports OpenAI's full schema. Log safe diagnostics for invalid counters without breaking valid output.
- [x] Extend the private response models and carry optional inference/usage metadata through `AgentTurnResponse` without changing conversation output. Preserve/log known usage when failed status or malformed output prevents a normal response result.
- [x] Carry immutable per-execution/request correlation through `ChatGPTAgent`, `OAIAgent`, configured native submission/branch execution, and single-message native invocation. Do not capture mutable execution state in cached adapters. Defer session accounting/isolation mechanisms.
- [x] Preserve native output order and attach optional inference metadata to its first generated `Message` exactly once per response, including function-call-only responses; do not attach it to user/function-result messages or every item in a multi-message response. Audit propagation through `NativeFunctionAgent`, `AgentRunner`, and `OrchestratorLive`.
- [x] Extend the existing filesystem message envelope and in-memory storage to retain outer inference metadata, outside hashed `MessageData`. Update message codecs/projections so round-trips preserve it; old records without metadata must remain readable and hashes/parents unchanged.
- [x] Preserve the first stored envelope through the event decorator on single-message and batch replay, including pending/confirmed observations; an omitted or replaced inference field must not reject identical immutable data or replace canonical metadata.
- [x] Log normalized usage with safe correlation when no owning message is stored. Accept loss on crashes/interruption/persistence failure; add no durable start records or standalone usage store. Missing usage remains unknown; never estimate from text length or claim no charge.
- [x] At submission completion, log known inference from the remaining unconfirmed journal suffix even if an earlier metadata-free write failed before the owner was attempted. Do not retry inference or add durable accounting records.
- [x] Ensure accounting failures do not block dispatch or trigger inference retries, and metadata handling does not turn a valid assistant reply into an accounting error.
- [x] Restart and inspect stored messages to prove the three core counters survive independently of debug logging. Exercise saved messages whose session-head publication fails without claiming independent usage durability.

**Acceptance gate:** the supplied `24576 / 12288 / 500` fixture survives parsing, normalization, attachment to one message, storage, and restart unchanged. A missing-usage response still works with `usage = None`; measured zero remains distinct. Failed/rejected responses without a stored message are logged only. Crash loss is accepted. No ledger, session summary/isolation, footer, pricing, or warming is necessary to accept this slice.

**Implementation evidence (2026-12-10):**

- `InferenceUsageSuite` uses fake HTTP clients with the real configured native adapters, runner and orchestrator for both dialects: `24576 / 12288 / 500` survives filesystem reopening; sessionless branches and single-message invocations are covered. Cached and concurrent executions retain distinct execution/request identities; multiple turns in one execution share only the execution ID.
- `OpenAiUsageSuite`, `OpenAiCodexSuite` and `OAISuite` cover exact numeric normalization (including values near `Long.MaxValue` and beyond Double precision), missing/null versus zero, optional subsets, terminal preference/duplicates/incomplete output and unchanged provider bodies. Rejected status/output and rejected decisions log normalized counts and correlation without fake messages.
- Shared `MessageSuite`, `StorageInMemorySuite` and `YallmoProtocolSuite` cover old envelopes/hash compatibility, Message/MessageMaybe JSON, replay/fork/rebase retention and public event/snapshot projections. New native responses preserve provider output order in stored messages and subsequent provider history; the first generated/stored message owns metadata. Existing stored histories are not rewritten. The first stored envelope wins on replay.
- Injected object/publication failures prove no additional model call is made; independently saved messages remain inspectable after failed session-head publication. Crash/interruption losses and unsupported legacy prompt-only/transcription/System One paths remain outside the guarantee.
- Initial post-format validation (before review corrections) passed: model JVM/JS 138 tests each; affected core JVM provider/orchestration/storage suites 813 passed, 2 skipped; core JS in-memory storage 6 passed; protocol JVM/JS 50 tests each; server invocation/submission 72 passed, 1 skipped. REPL and web test compilation passed. No live/billable inference was used.
- Review follow-up reproduced and corrected both coverage findings: `StorageEvents` now compares immutable data and uses the first stored envelope for single/batch observations; completion logs known metadata even when an earlier non-owning write blocks the owner. Ten added regression cases failed before the fixes and passed afterward: four orchestration replays across memory/filesystem with original/omitted metadata, four single/batch canonical-observation cases with omitted/replaced metadata, and two historical failure-before-owner cases across memory/filesystem. The native-order correction revises these to fail the first generated reasoning owner itself, preserving safe logging and no-retry coverage rather than asserting reordered text precedes its owner. The correctness review had no actionable findings; neither coverage finding was declined.
- Fresh post-correction/post-format validation passed: selected core orchestration/storage/provider suites **417 passed** (including `InferenceUsageSuite` 29 and `OrchestrationEventsSuite` 36); protocol **50 passed**; server invocation/submission **72 passed, 1 skipped**. `core/compile`, `modelJS/compile`, `coreJS/compile`, `protocolJS/compile` and `server/compile` passed. Only four correction-touched Scala files were formatted. The complete model/JS test suites and broad-core SDLC tests were not rerun in this follow-up; their earlier evidence above is historical, not a fresh result.
- Final independent read-only review found no remaining high/medium actionable issues and supported Phase 1 acceptance. The parent then reran `model/testOnly fmgp.yallmo.model.MessageSuite`, the five focused core provider/inference/event suites, `protocol/testOnly fmgp.yallmo.server.jsonrpc.YallmoProtocolSuite`, and `modelJS/testOnly fmgp.yallmo.model.MessageSuite`: **199 tests passed** (23 model JVM, 103 core, 50 protocol, 23 model JS). Phase 1 is accepted within the approved best-effort scope. The original staged documentation changes remain untouched in the index; no implementation changes were staged or committed.
- A broader `core/test` run also encountered seven existing SDLC checkpoint failures (`Cross-filesystem moves are not supported`) in untouched filesystem/SDLC code; broad-core SDLC failures were already tracked in `PLANS.md`. These do not constitute a clean full-core acceptance run. The temporary adapter-type regression found in that run was fixed and `AgentCatalogSuite` passed in subsequent affected-suite validation.

### Phase 2 — pure calculations and scoped summaries

- [ ] Implement one shared pure usage-summary module consumed by server and both clients; do not duplicate arithmetic in terminal/web views.
- [ ] Derive input, output, cached, uncached-including-writes, optional ordinary-uncached/write buckets, total, latest-request hit percentage, and weighted session hit percentage using the [reference formulas](OPENAI_PROMPT_CACHE_AND_USAGE.md#3-calculation-rules).
- [ ] Track available coverage from unique stored inference records: requests with usable input/output and requests with cache reports. Suppress or qualify incomplete totals/ratios rather than using missing fields as zero. Invalid omissions are indistinguishable from missing fields after restart; log-only/crashed calls are not enumerable, so do not claim a complete attempt count or persisted invalid-record coverage.
- [ ] Design session attribution/isolation and fork rules, then aggregate stored metadata by unique `requestId` and explicit execution/session scope, not merely current message ancestry. Inherited/copied metadata must not become a new charge. Define a way to query sessionless execution usage; do not assume Phase 1 already supplies complete historical attribution.
- [ ] Define stable latest-request ordering across executions independently of response completion order, plus predecessors within comparable execution/context lineage. Add the necessary correlation/order/reset metadata before enabling diagnostics; Phase 1 identities alone do not prove continuity. Do not compare concurrent requests, unrelated sessions, or separate fork runs merely because timestamps are adjacent. Make context resets explicit for rebase/summary/compaction or unknown continuity.
- [ ] Apply Pi-style `min(previousInput, currentInput) - currentCached` inference, its caching-evidence rule, and the `> 1024` counting threshold. Store/recompute the diagnostic as derived data, not a provider fact.
- [ ] Carry a model-change marker; count re-billing across an explicit same-lineage model switch as Pi does, but do not claim a cross-model cache entry should have been reusable.
- [ ] Keep warning presentation thresholds separate from counted misses: `>= 20,000` tokens or, once pricing exists, `>= $0.10`. Missing cost does not disable token-based warnings.

**Acceptance gate:** summaries over the same stored inference records can be rebuilt after restart and match incremental views, deduplicated by request identity. Head changes and inherited history do not duplicate recorded charges. Explicitly qualify the scope as recorded usage; do not imply log-only or crash-lost calls can be recovered.

### Phase 3 — connected protocol and client state

- [ ] Add a read-only usage-summary query to the existing shared protocol and an authorized server implementation; proposed name `sessions.usage`, not an existing method. Specify session-versus-execution scope and how callers obtain/select sessionless execution IDs; do not promise an unreachable query scope.
- [ ] Expose stable latest-request/summary revisions or cursors. Bootstrap from a snapshot and integrate usage changes into the existing subscription/state mechanism; replay/reconnect must reconcile by request identity rather than adding counters twice.
- [ ] Define scoped authorization and capability advertisement consistently with the current server contract. Do not expose credentials, raw provider bodies, server filesystem paths, or accounting diagnostic logs in normal UI DTOs.
- [ ] Update `server/PROTOCOL.md`, `YallmoProtocol.scala`, `OrchestratorRpc.scala`, `OrchestratorClient.scala`, and `OrchestratorWSClient.scala` together as required by the coordinated client/server contract.
- [ ] Share client summary state through `client-harness`; ordinary UI refresh must not execute a model request or rescan all messages. Avoid a polling timer when pushed state can supply updates.

### Phase 4 — footer/status usage summary

- [ ] Add a Pi-like summary to terminal status presentation and the web harness's active conversation view.
- [ ] Show cumulative ordinary uncached input/output/cache reads/known writes and **latest request** `CH` percentage. If ordinary input cannot be separated from writes, label the inclusive uncached value explicitly rather than calling it the ordinary bucket.
- [ ] Supply exact counts and scope labels in the details/legend. Distinguish unknown, measured zero, partial coverage, and a real 0% hit rate.
- [ ] Preserve status-line width handling, agent/model identity, terminal control sanitization, and readable web labels. Do not rely only on color or arrow symbols.
- [ ] Until pricing is delivered, omit the dollar badge or display `Cost N/A`; do not render fabricated `$0.000`.

Consult the Scala.js/Laminar and current web-guidance skills before implementing web markup, reactive ownership, or styles. This plan specifies behavior, not a frontend implementation.

### Phase 5 — session details and miss notices

- [ ] Extend the existing REPL grammar with an explicit details operation (proposed `/session info [id]`) while preserving list/resume syntax. Add the equivalent web session details view.
- [ ] Show session identity/safe storage reference, stored message counts by role, function-call/result counts, recorded model-request counts, usage coverage, token totals, cached percentage, and estimated re-billed tokens/miss count. Label accounting as recorded usage, not a complete bill.
- [ ] Distinguish message inventory scope from usage execution scope. Message/tool counts come from stored conversation artifacts, not token responses; document treatment of unknown roles and off-head branches.
- [ ] Show cache warming as `Not implemented`, not `off` as if an available feature were configured. Do not invent a scheduled refresh time.
- [ ] Make large-miss notices configurable, with conservative language: timing/model-change evidence, not an asserted provider expiration cause. No notice does not mean a hit.
- [ ] Verify the supplied Pi example's arithmetic (`308792`, `259072`, `49720`, `4539`, `313331`, `83.9%`). Its one 9,023-token inferred miss requires per-request fixtures; aggregate totals alone cannot reproduce it.

### Phase 6 — optional pricing, after token accounting is trusted

- [ ] Add effective model/service-tier pricing with currency, source, timestamp/version, and explicit unknown/subscription states.
- [ ] Price ordinary input, reads, write-retention tiers, and output separately; optional reasoning counts are subsets, not another charge automatically added to output.
- [ ] Label estimates separately from provider-reported charges and invoices. Compute estimated re-billing premium only when appropriate rates are available.
- [ ] Keep external tool/image/audio fees and other usage scopes separate unless an explicit accounting rule integrates them. A token-only estimate is not necessarily the complete bill.

Cache warming is a separate future proposal. If introduced, design separate non-conversation usage records for it; the Phase 1 message metadata design does not implement such storage. Never fabricate assistant messages to represent warming.

## 4. Validation matrix

| Area | Required cases |
| --- | --- |
| Parsing | Core example; recognized optional details; unknown fields ignored without a raw copy; absent/null usage/details; measured zero versus missing; invalid numeric types/ranges and inconsistent subsets logged/omitted without breaking valid output. |
| SSE | Terminal usage wins; text deltas do not multiply usage; function-call-only and incomplete responses; duplicated terminal events; missing terminal event; failed responses with usable usage logged before rejection. |
| Mapping | Responses and Chat Completions normalize identically; exactly one owning message per response; user/function-result messages have no inference; rejected/no-message responses log usage only; reasoning/write details are not double-added. |
| Persistence | Metadata survives message restart/round-trip and is optional on old records; existing hashes/parents unchanged; separate retries get distinct request IDs; missing usage versus zero; storage/publication failure does not retry inference. Crash-loss recovery is not required. |
| Attribution | Phase 1: request/execution correlation remains request-local through cached adapters; multiple calls per execution, same-output separate calls, sessionless native branch/invocation, and unsupported call-path coverage. Later: session isolation/attribution, fork inheritance, head movement/rebase, durable ordering/lineage, and request deduplication. |
| Calculations | First request; new-only uncached suffix; partial/full cache miss; `1024` ignored versus `1025` counted; shrink/growth; model switch; reset; missing predecessor/cache data; weighted rather than mean percentages. |
| Protocol | Query authorization, safe DTO projection, capability behavior, snapshot/delta race, reconnect/replay, and coordinated server/client serialization. |
| UI | Latest versus cumulative hit rates; unknown versus zero; partial coverage; narrow terminal/mobile layout; role/tool/request counts; no sensitive file path; no fake warming/cost. |

Run the narrow relevant model/core/storage/protocol/server/REPL/web suites for each slice, then connected integration tests. Confirm sbt project IDs and suite names from `build.sbt` before issuing commands. For Scala implementation changes, format touched Scala files after validation without accepting unrelated formatter rewrites. Add a real-provider smoke test only as an explicit, potentially billable acceptance step; fixtures alone do not prove provider cache hits.

## 5. Delivery rule

**Do not start with the footer.** Phase 1 is complete when normalized provider facts are stored once on their owning messages and survive ordinary restart, with request/execution correlation and accepted best-effort loss. It does not require an exact ledger or session accounting/isolation. Phase 2 establishes scoped arithmetic and the additional attribution/ordering it needs; later phases expose those facts/calculations to both clients. Advance each phase with focused evidence, and update this plan's status without describing unchecked phases as implemented.
