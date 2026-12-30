# Recorded native inference usage: current contract

## Scope and status

Phase 1 is accepted at baseline `86fe7ab`: preserve normalized provider facts on ordinary messages. Phase 2A adds **pure read-time calculations over caller-selected loaded messages**. The user retracted Phase 2B persistent totals/origin attribution and Phase 2C automatic dispatch/lineage integration. Those implementations and their tests were removed; no background accounting state was moved into another module. Phase 3 message-level delivery to existing frontend state is verified and accepted after independent review and fresh parent checks; tests/documentation were sufficient and no production propagation changes were necessary. A separately approved DEBUG-only per-message UI slice now renders existing inference facts in Chat and Graph. The separately requested normal-mode web footer is now implemented using shared model calculations over existing frontend headers. Terminal status, session details and pricing remain pending.

Earlier Phase 2 integration acceptance and 899-test results are historical for discarded code, not current certification. This document describes the retained contract, not a materialized totals/recovery-index design.

## Phase 1 facts remain unchanged

`AgentTurnRequest.turnId` defaults to `TurnId.fresh`. Native adapters reuse this host-only ID in inference metadata, logs, and debug capture metadata/filenames (`<turnId>-request.json` and `<turnId>-response.json`); request copies preserve it, and new loop iterations construct fresh requests. `ExecutionId` and its generation remain unchanged. The ID never enters provider-visible JSON. Inference JSON requires `turnId`; there is no legacy `requestId` alias or automatic migration for old metadata. Captures remain best-effort and may be absent.

Provider debug request files contain the HTTP-boundary `payload` (including configured cache keys), not a duplicate body field. Response files contain structured `raw`: JSON bodies directly or an ordered array of SSE event objects with parsed `data`, retaining repeated events and raw usage. Non-JSON event data and plain-text error bodies stay text; wire whitespace/framing is not retained. Response bodies are captured before status/output validation; native adapters retain this evidence alongside their normalized response summary. Private `raw` data is unredacted and can contain sensitive continuations; request payloads remain redacted. Audio requests keep blob-reference previews, and sensitive-workflow suppression still prevents capture. Headers are not captured. This diagnostic data is not inference metadata and does not enter stored messages or public projections.

Configured native Chat Completions and Codex Responses adapters normalize optional `ModelUsage` counters. Their optional outer `Message.inference` contains exactly `turnId`, `executionId`, optional configured `providerId`, `model` and optional `usage`. The first generated message in native provider output order owns metadata once, including reasoning/function-call-only output. Other response messages and function results do not duplicate it.

Metadata remains outside hashed `MessageData`; message IDs, parent links and provider-visible payloads do not change. Message codecs, stored artifact envelopes, event/snapshot projections and first-stored-envelope replay retain those source facts. Old messages without metadata remain readable. `RunContext.executionId` remains explicitly optional, and the single `AgentInvocation.invoke` returns `InvocationOutput`.

Usage is extracted before response status/output validation. Rejected/failed responses without a stored owner are logged safely, not written to a ledger or fabricated conversation messages. Crash, interruption, transport and persistence failures can lose records; logging is not a summable accounting store. Unsupported legacy prompt-only inference, transcription and System One are not silently included. No model request is made to obtain a measurement.

Storage persists normal messages, session references and blobs only. Its Phase 1 constructors, session records and interface have no usage totals, lifecycle markers, private context cursors, ordering counters, accounting methods, rebuilds or repairs. Session/event/protocol/web summary DTOs have no stored usage summary. Managed history, stale-work fences and rebase semantics remain Phase 1 behavior.

## Existing message-level delivery (Phase 3; accepted)

Usage travels on the owning message, not a session summary. Existing `SessionSnapshot.messages`, subscription baseline/pending messages, and pending/confirmed updates carry `MessageSnapshot.inference` from the domain/event projection. There is no `sessions.usage` RPC, usage-specific subscription, capability or frontend accounting cache.

The frontend session feed retains those snapshots by existing message ID; conversation state retains the confirmed transcript and pending overlay. The shared message repository keeps inference on content-free headers and after explicit `messages.read` body hydration, including subsequent cache reads. Loading metadata needs no body request; hydration uses only the existing body requests. Duplicate/replayed deliveries and a replacement stream baseline retain the same metadata without adding transcript items. Same-ID metadata/content conflicts are still rejected by the repository, not silently merged.

Missing inference, inference with `usage=None`, absent individual counters and `Some(0L)` remain distinct. A reasoning or function-call message may own inference; assistant siblings and function results do not acquire copies. Public projections and hydrated bodies retain public summaries only, never opaque provider continuations, raw provider usage, prompts or credentials as accounting metadata. Existing authorization/redaction rules are unchanged. This delivery does not render usage, calculate a view summary, infer latest/lifetime spending or estimate cache misses.

## DEBUG-only message inspection

The existing DEBUG setting reactively shows **Inference details** inside the shared expanded message card: Chat transcript/pending cards, Graph message/session-head inspectors reuse it. It displays only `MessageSnapshot.inference`: request/execution IDs, configured provider ID (or **Unavailable**), model and all eight optional normalized counters. Messages without inference metadata omit the entire section. When inference exists but `usage=None`, only identity/provider/model fields are shown; individual missing counters in a reported usage object say **Unknown**, not zero. Fields use compact monospace `label: value` lines, with labels beside values rather than separated into equal-width columns, and long metadata wraps within the card. `Some(0)` displays `0`, including on reasoning/tool-call owners. DEBUG-off removes inference details; existing body collapse hides them without changing collapse or lazy body loading. Toggling DEBUG does not fetch metadata, submit work or make any request.

This is a read-only labelled text presentation with wrapping for narrow cards, not a usage calculator. No totals, footer, price/cache-hit estimate, new toggle, persistence, RPC, storage or accounting state is introduced. Phase 3 transport remains accepted; this slice does not complete Phase 4 overall.

## Web footer/status usage

The shared Chat composer now includes a normal-mode usage footer (also reused by the Graph session composer). It summarizes exactly the displayed loaded transcript plus server-pending observations, including inherited history, not session-lifetime spending or a complete bill. Pending-to-confirmed delivery, replay and copied turn IDs do not add another request. Switching conversations derives a fresh summary from that conversation's headers; no accounting state is retained.

The compact line shows uncached input, output, cache reads and known writes. Ordinary uncached input is shown only when every recorded request has the required input/read/write counters; otherwise it explicitly says **Uncached incl. writes**. Missing values say **N/A**, measured zero says **0**, and incomplete metric coverage says **partial**. Known writes are optional and remain a subset when the uncached figure includes them. **Last CH** uses the last inference-bearing message in displayed transcript order, not latest dispatch time; an unmeasured last inference clears any older percentage. **Avg CH** is the token-weighted cache-hit percentage across unique requests reporting both counters: `sum(cache reads) / sum(inclusive input)`. Incomplete coverage is marked **partial**. The last recorded model is shown separately from the configured agent selection.

**Context** shows the last recorded inference's size relative to that model's window (e.g. `5.8%/272k` for 15,776 tokens). It uses the positive provider total when available, otherwise same-request input plus output, retaining a reported zero if no calculation is possible. DEBUG identifies the source. It neither sums turns nor estimates later messages. The frontend matches exact model IDs to window sizes from the [Pi sandbox template](../docker/yallmo-sandbox/kit-pi/templates/models.json); headers do not advertise limits. Unknown models show the measured token count alone. Missing measurements show `?/272k` for a known window or `N/A` when both are unknown.

A native keyboard-accessible disclosure contains exact counts, per-metric coverage and the scope/legend. The entire disclosure, including its **Transcript + pending** request-count summary and explanatory text, appears only while the existing **DEBUG** setting is enabled; turning DEBUG off hides it even when expanded. The compact usage/model line remains visible in normal mode. DEBUG toggles do not issue requests. It is not the proposed session-details view. Loading or stale/not-live history is labelled, and conflicting records qualify the summary. Layout wraps on narrow screens and long model names remain escaped text. No pricing, cache-miss estimate, warming, new RPC, body hydration, backend/storage change or persistent aggregate is introduced. Only compact-number/percentage presentation rounding lives in the view; token arithmetic, validity, deduplication and coverage remain in `model`.

## Pure interface

```scala
import fmgp.yallmo.model.usage.*

// The caller chooses and loads the records; this function does neither.
val summary = UsageSummary.fromMessages(selectedMessages)
val input = summary.totals.metric(UsageMetric.Input)
val hitRatio = summary.totals.hitRatio
```

`fromMessages` accepts `Iterable[Message]` and returns immutable `UsageSummary(totals, groups)`. `fromInferences(Iterable[(MessageId, InferenceMetadata)])` exposes exactly the same calculation for content-free projections; `fromMessages` delegates to it. It has no IO, storage dependency, root cache, incremental index, session attribution, events, network or model calls. The web footer passes existing message-header records to this interface. `measure(Option[ModelUsage])` provides the single-request arithmetic independently.

A summary describes **only the supplied selection**. Selecting a transcript does not establish all work performed for its session; selecting inventory can include off-head work without proving its origin. Callers must not label either a complete provider bill or session-lifetime spending. Messages without inference are not recorded requests. An inference with `usage=None` is a recorded request with no measured token coverage.

## Request identity and conflicts

Deduplicate identical `turnId` values **before** configured-provider/model grouping. Copies/rebases of an inference do not multiply its recorded count. Different turn IDs remain different calls even if their payloads or counts match.

If a request ID has conflicting metadata, select one **whole record** by lexicographically smallest owning message content address, then metadata JSON as the same-address tie-break. Never merge fields from conflicting reports. This is deterministic across permutations and independent of physical insertion/completion order; it does not prove which conflicting report is true. `conflictingRequests` in total/group coverage qualifies the selected result. Identical metadata on several messages is not a conflict. Group by the exact configured `Option[ProviderId]` and model; unknown provider is distinct from every configured provider.

## Arithmetic and coverage

All sums, differences and paired ratio operands use `BigInt`, including intermediates and JVM/JS JSON round trips. No `Long` sum or floating-point average is used.

For each metric, `knownSum` is the sum of valid reported/derivable values, and `reportedRequests` is its coverage numerator. `recordedRequests` is the denominator of unique selected inference IDs, including requests with `usage=None`. A zero known sum without coverage is **unknown**, not measured zero; `Some(0)` has coverage. Invalid negative counters and invalid known subset relationships are excluded only where needed, preserving independent valid reports.

With inclusive input `I`, cache read `C`, output `O`, and explicit total cache write `W`:

- Calculated total is same-request `I + O`, never separate aggregate input and output cohorts.
- Uncached including writes is same-request `I - C`, requiring both values and `C <= I`.
- Ordinary uncached is same-request `I - C - W`, requiring all three. Missing writes are not zero and tier sums do not invent a write total.
- Known writes must fit `I - C` (or `I` if cache read is unavailable). Individual tiers and their known sum must fit known write/input bounds. Reasoning must fit known output. Invalid optional subsets do not erase independent input/output/reported total.
- Provider `reportedTotalTokens` remains independent; it is never substituted for or silently reconciled with calculated total.
- Input already includes cache reads/writes; output already includes reasoning. Do not double-add subsets.

`hitRatio` is an exact weighted pair `(sum(C), sum(I))` over requests with **both** valid input and cache-read reports. Other input-only/cache-only requests do not enter either operand. `coveredRequests` and `eligibleRequests` expose the paired cohort and all unique recorded requests; `partial` indicates incomplete request coverage. A zero denominator returns `None`; positive input with measured zero cache returns a real zero ratio. Presentation/rounding is left to callers.

## Explicitly deferred

No origin attribution, lifetime spending, latest dispatch, predecessor/reset tracking, rendering digest, continuation projection, automatic cache-rebilling formula/diagnostic or pricing is retained. Phase 1 timestamps, ancestry and request/execution identities do not prove causal comparability or session lifetime. Fork inheritance cannot be turned into own spending by guessing. Future ordering/lineage and UI work beyond the DEBUG inspection and web footer require separate approval; message metadata delivery and this frontend-only footer need no new summary query. `FIXME-MessageData-Seq-MessagePayload.md` remains unchanged and deferred.

## Validation

### Frontend-only web footer

Post-format checks passed **15 model tests on JVM and 15 on Scala.js**, plus **330 web-harness Scala.js tests**, including six new footer presentation regressions. The projection entry point is checked against full-message summaries, including conflict permutations. **125 Node tests** and the complete **76-test synthetic Chromium recovery/layout suite** pass; three new browser scenarios cover normal-mode rendering from reasoning headers without body reads, keyboard access to exact values, pending/confirmation/replay, unknown versus zero, session switching, escaping, mobile wrapping and enlarged text. An existing DEBUG layout test now reads label/value rectangles atomically so transcript follow-scroll cannot move between its measurements; its alignment assertions are unchanged.

`webHarness/fastLinkJS`, `webHarness/fullLinkJS`, the Vite production build and `git diff --check` pass. The Vite build reports large-chunk warnings. The default Playwright browser revision was absent; the existing executable override used installed `/opt/playwright-browsers/chromium-1255/chrome-linux-arm64/chrome`, with no browser installation or dependency changes. No real providers were called. Logs: `/tmp/yallmo-usage-footer-final-scala.log`, `/tmp/yallmo-usage-footer-all-web.log`, `/tmp/yallmo-usage-footer-node.log`, `/tmp/yallmo-usage-footer-final-browser.log`, `/tmp/yallmo-usage-footer-build.log`. This validates the web footer, not terminal status, session details, pricing or provider cache-hit behavior.

### DEBUG-only UI slice

Post-format checks: **129 Scala.js tests**, **11 focused Node layout/sidebar tests**, and **19 synthetic Chromium browser tests** passed (none failed/skipped). Three new formatting tests cover identity, all eight exact counters (`24576 / 12288 / 500` core values), missing usage/provider and unknown-versus-zero. Two new browser tests exercise actual Chat and both Graph inspectors: DEBUG gating/toggles without requests, body collapse/lazy reads, reasoning/tool-call owners, absent metadata, escaping and long-value wrapping. The browser run also includes the existing Graph sidebar/DEBUG/mobile regressions. Pending delivery remains covered by the existing model/feed tests, not a new browser scenario.

`webHarness/fastLinkJS`, `webHarness/fullLinkJS`, the Vite production build and `git diff --check` pass. Logs: `/tmp/yallmo-debug-inference-postformat.log`, `/tmp/yallmo-debug-inference-node.log`, `/tmp/yallmo-debug-inference-browser-postformat.log`, `/tmp/yallmo-debug-inference-vite-build.log`. The default Playwright browser was missing; the existing executable override used installed `/opt/playwright-browsers/chromium-1255/chrome-linux-arm64/chrome`, with no installation or dependency changes. No real providers were called. These are focused UI checks, not full-repository certification or Phase 4 overall acceptance.

Independent review approved the DEBUG-only slice with no issues. Fresh parent acceptance passed **72 Scala.js tests** and **19 Chromium browser tests**, including both new inference scenarios and the existing Graph/sidebar/mobile suite. Parent logs: `/tmp/yallmo-debug-inference-parent-tests.log` and `/tmp/yallmo-debug-inference-parent-browser.log`. The approved installed-browser executable override was reused; no browser installation, dependency addition, staging or commit was performed.

### Phase 3 delivery (accepted)

Fresh post-format focused validation: **200 passed, 0 failed/ignored**. `YallmoProtocolSuite` passes on JVM and JS (50 each); Scala.js `ChatSessionFeedSuite` (12), `RpcMessageSourceSuite` (14), `ChatModelSuite` (32) and unchanged `MessageRepositorySuite` (22) pass; unchanged JVM `OrchestratorRpcSuite` (20) passes. Three new frontend regressions share one six-message public-projection fixture; the existing protocol inference test is expanded. They cover history and subscription baselines through codecs, pending/confirmed ownership, replay/duplicates/replacement streams, body hydration/cache/header reads, unknown versus zero, all eight exact normalized counters (`24576 / 12288 / 500` core values), and private-continuation redaction. Repository omitted/replaced metadata conflicts remain rejected. No production, protocol schema or storage code changed.

Logs: `/tmp/yallmo-phase3-preformat-tests.log` (180 passed), `/tmp/yallmo-phase3-format.log` (only five touched Scala test/fixture files), `/tmp/yallmo-phase3-postformat-tests.log` (200 passed). Initial validation exposed only a test-fixture participant-list mismatch, corrected in the expectation without changing production. No live/billable providers or browser-rendering tests were used. These are focused delivery checks, not a complete repository or provider certification. Independent review approved the slice with no issues. The parent subsequently reran the same **200 tests**, all passing with none ignored: `/tmp/yallmo-phase3-parent-acceptance.log`. No production changes, storage logic, new RPCs, accounting state or visible usage UI were introduced.

### Accepted Phase 2A / rollback evidence

Fresh post-format fixture validation for this rollback passed **974 tests**, none failed or ignored:

| Selection | Passed |
| --- | ---: |
| Model JVM: UsageSummary, Message, Session, RunContext, AgentTurn | 62 |
| Same model suites on JS | 62 |
| Focused core JVM inference, storage and orchestration paths | 587 |
| Focused shared core JS storage/invocation/native/identity/System One history paths | 86 |
| Protocol JVM / JS | 50 / 50 |
| Server RPC | 20 |
| Existing Chat/Graph web model suites | 57 |

`UsageSummarySuite` has 14 tests on each platform, covering large exact sums/codecs, zero/missing, cohort arithmetic, subset/tier bounds and overflow, caller selection, groups, copied requests and conflicting permutations. The retained server fallback regression still asserts metadata/info preservation without usage propagation.

Logs: `/tmp/yallmo-rollback-postformat-tests.log`, `/tmp/yallmo-rollback-postformat-consumers.log`, `/tmp/yallmo-rollback-scalafmt-exact.log`. All 12 checked consumer projects compile: model/modelJS, core/coreJS, protocol/protocolJS, clientHarnessJVM/clientHarnessJS, server, repl, webHarness and fabiopinheiroPortfolio. Only the four retained changed Scala files were formatted, after initial validation. These are focused fixture/compile results, not full-repository or live-provider certification. No real providers were called; unrelated broad-core SDLC fixes were not attempted.

Independent review approved the working-tree rollback and pure Phase 2A calculation with no findings. Fresh parent acceptance then passed **249 tests**, none failed or ignored: model JVM/JS 37 each, core inference/storage 55, protocol JVM/JS 50 each, server RPC 20. Parent evidence: `/tmp/yallmo-rollback-parent-acceptance.log`. This accepts the current read-time-only scope; it does not restore acceptance of the removed storage/runtime integration. The index remains externally managed and may still contain older staged Phase 2 versions: reconcile staging explicitly before committing the tested working tree.
