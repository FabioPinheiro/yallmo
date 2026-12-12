# Plan: persist model usage, then add cache diagnostics and UI

**Status:** Phase 1 provider facts are implemented and accepted at baseline `86fe7ab`. Phase 2A is implemented and accepted as pure read-time calculations over caller-selected loaded messages after independent review and fresh parent checks. The user retracted Phase 2B persistent totals/origin attribution and Phase 2C automatic dispatch/lineage integration; those implementations have been removed, not moved elsewhere. Phase 3 message-level frontend delivery is verified and accepted after independent review and fresh parent checks; delivery required tests/documentation only because no production propagation gap was found. A separately approved DEBUG-only per-message UI slice is implemented and accepted. The subsequently requested frontend-only footer is implemented using shared model calculations and existing message headers; terminal status and Phases 5–6 remain pending. Prior Phase 2 acceptance and its 899-test runs are historical evidence for discarded code, not certification of the current scope. See [the current contract](RECORDED_USAGE.md).
**Priority:** persist provider-reported `input_tokens`, `cached_tokens`, and `output_tokens` before implementing calculations or UI.
**Behavior/UI reference:** [OpenAI prompt cache and usage](OPENAI_PROMPT_CACHE_AND_USAGE.md).
**Separate cache-key slice:** [Typed session-scoped cache keys](OPENAI_CACHE_KEY_DESIGN.md) use the exact session ID value through `RunContext` and native Codex requests. Generic OAI serialization and retention policy remain unchanged; this does not reintroduce the retracted accounting/lineage integration.

## Goal and non-goals

Preserve provider-reported usage on stored messages first, followed by shared calculations, a Pi-like footer, and a session details view for connected terminal/web clients. This is best-effort recorded-response accounting, not an exact billing ledger.

Initial scope: configured native model turns through the ChatGPT Codex Responses and OpenAI-compatible Chat Completions paths, including session submissions, sessionless branches, and configured single-message native invocations. Preserve usage for both text and function-call-only responses. Explicitly identify calls outside this initial coverage, including legacy prompt-only inference, transcription, and System One; do not imply all model activity is accounted for. Tool-only invocations do not create model usage.

User-approved simplifications: record only after receiving a response; attach optional inference metadata to the outer `Message`, outside hashed `MessageData`; log usage when no message is stored; accept loss on crashes or persistence failure. No durable attempt-start records, separate usage store, raw usage copy, or persisted availability/validation diagnostics. Phase 1 carries per-execution/request correlation. Phase 2A computes summaries only when explicitly given loaded messages; no session totals, origin/dispatch/context metadata, or accounting state is maintained in storage or another runtime module.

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

There is no `availability`, `validationIssues`, or `rawUsage` field. Per-response metadata stores normalized reported counters only, not raw JSON or derived totals/ratios. Phase 2A calculates derived totals/coverage at read time only; provider facts remain only in response metadata.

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
    turnId: TurnId,
    executionId: ExecutionId,
    providerId: Option[ProviderId],
    model: String,
    usage: Option[ModelUsage]
)
```

These shapes are now implemented in the shared model. `TurnId` identifies one actual model call; allocate it in memory before dispatch, and allocate a different ID for every retry that really calls the provider. `ExecutionId` groups calls from one agent-program execution, not a whole session. `ProviderId` identifies the configured Yallmo provider connection, not an external company, credential, or endpoint URL; it is optional when no configuration identity is available. Model usage is optional even when inference metadata exists: `usage = None` means no usable counters were reported. Individual absent counters remain unknown; `Some(0L)` is measured zero.

Providers normalize usage and return request-local metadata; they never receive arbitrary storage access. Carry immutable execution/request context explicitly through configured native calls, not cached mutable "current session" state. This is correlation plumbing, not Phase 1 session accounting/isolation machinery.

**Attach metadata once per response.** User messages and function results normally have `inference = None`. If a response produces several messages, attach the metadata to the first generated message in provider output order, including a reasoning or function-call message when there is no assistant text; leave the other messages without it. Later totals sum unique `turnId` records, not every message indiscriminately. Copying/rebasing content is not another inference; do not mint new request identities for it or duplicate charges.

### Storage and failure policy

Use the existing storage root and message store: with `--storage ./yallmo-storage`, inference metadata is persisted alongside its owning message in `./yallmo-storage/objects.jsonl`. Extend the message artifact envelope with optional `inference` **outside** its hashed `value: MessageData`. Keep `MessageId = hash(MessageData)`, parent links, and provider-visible payloads unchanged. Existing records without metadata remain readable. Update file-backed/in-memory storage and message serialization/projection paths together so outer metadata is not silently discarded. No `usage/` directory, `usage.jsonl`, or separate ledger is required.

Extract usage as soon as the response envelope or terminal SSE response is available, **before output/status validation** can reject it. For accepted output, carry the metadata to ordinary orchestrator-owned message persistence. For failed/rejected responses or other cases with no stored owning message, log the known normalized usage and safe request/execution correlation only; do not fabricate conversation messages or persist standalone usage records in this slice. Submission completion also logs metadata from the remaining unconfirmed journal suffix when an earlier write prevented the owning message from being attempted. These diagnostic logs can repeat a request already logged on a failed write; they are not a summable usage ledger. Do not log full bodies, prompts, credentials, or opaque reasoning for accounting.

No attempt-start record is written. A crash, interruption, transport failure, or failed message write may leave no durable usage record, and this loss is explicitly accepted. Missing records do not mean free inference. Log accounting failures safely; do not block dispatch merely because accounting is unavailable, reject a valid answer solely because its accounting failed, or retry inference to repair accounting. Existing conversation-persistence behavior is otherwise unchanged. A stored message remains inspectable even if its session-head publication fails, but there is no independent durability guarantee for usage.

### Read-time calculations and deferred integration

Phase 1 retains request/execution identities, not a complete record of attempted calls. Phase 2A accepts a caller-selected collection of loaded messages and deduplicates request IDs before calculating totals and configured-provider/model groups. It does not choose session or execution scope for the caller. Session origin attribution, lifetime totals, fork accounting, dispatch ordering and comparable context lineage are deferred. Do not invent these from ancestry, timestamps or request UUIDs. The actual current contract is [Recorded native inference usage](RECORDED_USAGE.md).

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

### Phase 2A — pure read-time calculations (implemented)

- [x] Small pure `UsageSummary.fromMessages(messages)` interface over caller-selected loaded messages; no IO or storage dependency, root cache, incremental index, or caller integration.
- [x] `BigInt` sums/intermediates and JVM/JS codecs; independent per-metric coverage over unique recorded requests, including `usage=None`.
- [x] Same-request `I+O`, `I-C`, and known-only `I-C-W`; subset validity including write/tier bounds; reported total remains independent.
- [x] Paired weighted cache ratio with explicit partial coverage; configured provider Option + model groups.
- [x] Deduplicate before grouping; deterministic whole-record selection by message content address then metadata JSON, with a conflict count qualifying the result. No truth, causal order or insertion order is inferred.

**Acceptance gate:** the same selected messages yield the same summary in any order, without writes, events, model calls or hidden state. Missing usage is not measured zero; copied request IDs do not multiply counts. A selection is not a complete bill or session-lifetime attribution.

### Phase 2B — persistent totals/origin attribution (deferred/retracted)

The user explicitly rejected accounting responsibility in storage. The former session summaries, lifecycle markers, private context cursor, storage-owned accumulator, rebuild/repair/overlay logic and execution-usage methods have been removed. No replacement background accounting module is introduced. Session/event/protocol/web DTOs retain their Phase 1 shapes, without stored totals.

### Phase 2C — automatic dispatch/lineage integration (deferred/retracted)

The dependent dispatch ordinals, origin/predecessor/reset metadata, host inference contexts, rendering digests, continuation reset plumbing and automatic cache-rebilling diagnostics have been removed. Phase 1 native request/execution correlation, output ordering, managed-history stale-work fences and unified invocation remain intact. Latest/causality/session lifetime cannot be inferred from Phase 1 facts.

**Historical status:** previous Phase 2A/B/C implementation reviews, 899-test runs and the parent 514-test run applied to the now-discarded integration. They are superseded in scope by the user's rollback instruction and must not be cited as current validation. The `StorageStore` interface remains byte-for-byte Phase 1. `FIXME-MessageData-Seq-MessagePayload.md` remains deferred and unchanged.

**Rollback validation:** the worker's fresh post-format selection passed **974 tests** and compiled 12 consumer projects. Independent review approved the bounded rollback and pure Phase 2A implementation with no findings. The parent then reran **249 tests**, all passing with none ignored: model JVM/JS 37 each, core inference/storage 55, protocol JVM/JS 50 each, server RPC 20. Parent log: `/tmp/yallmo-rollback-parent-acceptance.log`; full evidence is recorded in [the current contract](RECORDED_USAGE.md#validation). These results do not certify the externally managed index, a clean full repository, or live-provider behavior. No staging or commits were performed.

### Phase 3 — message-level usage delivery to frontend state (accepted)

**Agreed scope:** usage travels as optional metadata on each owning message, through the existing message protocol. `EventMessage.inference` and `MessageSnapshot.inference` already exist from Phase 1. Do not add a `sessions.usage` method, a usage-summary DTO/event stream, persisted session aggregates, or another accounting module. This slice verifies delivery into existing frontend message state; visible usage UI is Phase 4 or later.

- [x] Verify ordinary message/session loading, individual message/header/body reads, subscription baselines, and pending/confirmed events preserve the owning message's `InferenceMetadata` and optional normalized `ModelUsage`.
- [x] Verify existing frontend message repositories, caches, session feeds and conversation state retain that metadata without reconstructing or dropping fields. No production propagation gap was found; delivery is tests/documentation only.
- [x] Add focused frontend regressions for initial loading, live delivery, body hydration, reconnect/replay and repeated delivery using the existing message IDs and stream lifecycle. No separate usage cache, deduplication index, timer or subscription was introduced.
- [x] Preserve absent inference, `usage=None`, independently missing counters and measured zero. Reasoning and function-call owners retain inference; assistant siblings and function results do not acquire copies.
- [x] Exercise public projection and wire codec round-trips into frontend state with the `24576 / 12288 / 500` fixture and optional counters. Existing authorization is unchanged and its server suite passes; private continuation sentinels remain absent from public projections and hydrated bodies.
- [x] Update protocol/usage documentation to describe this existing message-level contract. No new method or capability advertisement is required merely to preserve a field already in the public message schema.

**Acceptance gate:** inference metadata is available unchanged on the corresponding frontend message after initial load, live delivery, hydration and reconnect, with missing versus zero preserved. Existing identity/replay/conflict behavior remains intact. No storage changes, model calls, session totals, background accounting state, new RPCs or visible UI are introduced. Later display-time summaries can use shared pure calculations over an explicitly selected set of messages; this phase does not wire that calculation into a view.

**Delivery evidence:** expanded `YallmoProtocolSuite` covers session/event/body projections and codecs across optionality variants. Three frontend regressions share `MessageUsageFixtures`: `ChatSessionFeedSuite` covers baseline/live/duplicate/new-stream/retired-callback behavior; `RpcMessageSourceSuite` sends real wire replies into the existing repository, clears between history and subscription baselines, hydrates each body once, checks cache/header retention and rejects same-ID metadata conflicts; `ChatModelSuite` checks retained conversation state through pending, confirmation and reload. The fixture retains all eight normalized counters, request/execution/configured-provider/model identities and message IDs; it adds no usage calculations or counters.

Fresh post-format validation: **200 passed, 0 failed/ignored** — protocol JVM/JS 50 each; frontend ChatSessionFeed 12, RpcMessageSource 14, ChatModel 32, unchanged MessageRepository 22; unchanged server RPC 20. Log: `/tmp/yallmo-phase3-postformat-tests.log`; exact-file formatter log: `/tmp/yallmo-phase3-format.log`. Only five test/fixture Scala files were formatted after initial validation. No live providers, production/schema/storage changes, new RPCs, session totals, accounting state or visible UI. Independent review approved the bounded slice with no issues. The parent then reran the same **200 tests**, all passing with none ignored; parent evidence: `/tmp/yallmo-phase3-parent-acceptance.log`. Phase 3 is accepted within this message-delivery-only scope. No staging or commits were performed.

### Phase 4 — footer/status usage summary

**Separate approved DEBUG slice:** expanded message cards now show the owning message's inference IDs, configured provider/model and optional usage counters when the existing DEBUG setting is enabled. Chat and Graph inspectors reuse the same renderer. Missing metadata/usage/counters remain distinct from measured zero. Independent review found no issues; fresh parent checks passed 72 Scala.js tests and 19 Chromium tests. See [the DEBUG contract and evidence](RECORDED_USAGE.md#debug-only-message-inspection). This does not implement the normal-mode footer, aggregates or the unchecked items below; no backend, storage or protocol changes were made.

**Current requested slice: web footer only.** Calculate on the frontend using `model`'s existing `UsageSummary`; no backend accounting, new RPC, session-details view or terminal implementation. `fromInferences` is a content-free entry point to the same shared calculation used by `fromMessages`.

- [x] Add a Pi-like summary to the shared web Chat/session composer, visible without DEBUG.
- [x] Summarize the displayed loaded transcript plus server-pending messages, including inherited history. Deduplicate using existing model logic; do not describe the selection as session-lifetime spending.
- [x] Show cumulative uncached input/output/cache reads/known writes. Use ordinary uncached only with complete required coverage; otherwise explicitly label **Uncached incl. writes**. Missing writes are not zero.
- [x] Show **Last CH** for the last inference-bearing message in displayed transcript order, not latest dispatch. Missing usage on that record yields `N/A`, never a stale earlier percentage.
- [x] Supply exact counts, per-metric coverage and scope labels in a keyboard-accessible **DEBUG-only** footer legend, including its request-count summary and explanations. The compact usage line stays visible without DEBUG. Distinguish unknown, measured zero, partial coverage, conflicts and a real 0% hit rate.
- [x] Preserve readable labels and last recorded model identity; wrap on narrow screens. Derive usage from headers, without fetching message bodies or retaining accounting state.
- [x] Omit cost until pricing is delivered; do not render fabricated `$0.000`.
- [ ] Add the equivalent terminal status presentation, preserving display-width handling, agent/model identity and terminal control sanitization. This is outside the current frontend-only request.

**Web acceptance gate:** existing header metadata produces model-derived counts without new RPCs; pending confirmation/replay does not double count; switching conversations does not leak totals; an unmeasured last inference clears CH; exact values and partial coverage remain inspectable at mobile widths. Session details, cache-miss diagnostics and pricing remain separate.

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
| Calculations | Current 2A: unique requests before grouping; conflicting-record permutations; independent coverage; zero/missing; same-request derivations; write/tier bounds; large exact sums/codecs; paired weighted ratio. Deferred 2C: comparable predecessors, cache-miss heuristic, thresholds, model switch and resets. |
| Protocol | Query authorization, safe DTO projection, capability behavior, snapshot/delta race, reconnect/replay, and coordinated server/client serialization. |
| UI | Latest versus cumulative hit rates; unknown versus zero; partial coverage; narrow terminal/mobile layout; role/tool/request counts; no sensitive file path; no fake warming/cost. |

Run the narrow relevant model/core/storage/protocol/server/REPL/web suites for each slice, then connected integration tests. Confirm sbt project IDs and suite names from `build.sbt` before issuing commands. For Scala implementation changes, format touched Scala files after validation without accepting unrelated formatter rewrites. Add a real-provider smoke test only as an explicit, potentially billable acceptance step; fixtures alone do not prove provider cache hits.

## 5. Delivery rule

**Do not start with the footer.** Phase 1 is complete when normalized provider facts are stored once on their owning messages and survive ordinary restart, with request/execution correlation and accepted best-effort loss. It does not require an exact ledger or session accounting/isolation. Phase 2A supplies pure calculations over explicitly selected loaded messages only. Phase 3 verifies message-level metadata delivery into existing frontend state without a new usage query or storage logic. Additional attribution/ordering, persistent summaries and automatic diagnostics remain deferred; visible UI and pricing work need separate approval. Advance each phase with focused evidence, and update this plan's status without describing unchecked phases as implemented.
