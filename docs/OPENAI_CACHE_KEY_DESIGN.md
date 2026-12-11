# Session-scoped cache keys

**Status:** implemented in the working tree; validation is recorded below. This is a cache-key slice, not a retention-policy, prompt-layout, storage-accounting, or usage-UI change.
**Approved direction:** `CacheKey` is a distinct opaque string type whose session-derived value is **exactly the `SessionId` value**. No hashing, truncation, random key, or hidden namespace.
**Related:** [cache behavior/UI](OPENAI_PROMPT_CACHE_AND_USAGE.md), [usage implementation plan](OPENAI_USAGE_IMPLEMENTATION_PLAN.md), and [recorded-usage contract](RECORDED_USAGE.md).

## Goal and interface

Separate session cache grouping from per-call tracing on the native ChatGPT Codex path: JSON `prompt_cache_key` and HTTP `session-id` use the exact optional `CacheKey.value`; HTTP `x-client-request-id` always uses `TurnId.value`. The request ID matches the existing inference/debug turn identity and is independent of whether a cache key exists.

```scala
import fmgp.yallmo.model.CacheKey
import fmgp.yallmo.orchestration.SessionId

val sessionId = SessionId.from("main").toOption.get
val key = CacheKey.fromSession(sessionId)
assert(key.value == sessionId.value)

val custom: Either[String, CacheKey] = CacheKey.from("my-cache-group")
```

`CacheKey` lives in `model/shared/src/main/scala/fmgp/yallmo/model/CacheKey.scala`. `from(value)` rejects blank strings and otherwise preserves the exact value. `fromSession(SessionId)` is a pure conversion and accepts the ID, not a whole loaded session. No codec is needed: the key is request-local host policy, not a persisted field or new RPC parameter.

The type distinguishes cache grouping from `SessionId`, `TurnId`, and `ExecutionId`; callers must convert deliberately. A cache key is not a credential, authorization scope, idempotency key, continuation/previous-response ID, hash of a prompt, or proof of a hit.

## Data flow

```text
OrchestratorLive.submit / managedSubmit
  publication's accepted SessionId -> CacheKey.fromSession
    -> AgentExecution.run(task, history, cacheKey)
      -> AgentRunner.runAccepted / runLoop
        -> RunContext.cacheKey
          -> NativeFunctionAgent.nextWith
            -> AgentTurnRequest.cacheKey
              -> OpenAiCodexTurnMapper -> JSON prompt_cache_key
              -> ChatGPTAgent -> OpenAiCodexClient.complete / completeAuthenticated
                -> HTTP session-id
AgentTurnRequest.turnId -> OpenAiCodexClient -> HTTP x-client-request-id
```

- `RunContext.cacheKey: Option[CacheKey]` defaults to `None` for existing contextless/direct construction.
- The private execution entry point accepts the host-selected optional key. Runner model turns, refreshed function contexts, recursive turns, and the final snapshot preserve it. Snapshot `copy`/append and continuation filtering retain it naturally.
- The native program copies it into `AgentTurnRequest`. Existing request-copy-based native binding, capability filtering and Coach preparation preserve it.
- `SystemOneHistoryDecision.prepare(history, currentContext)` refreshes messages via `currentContext.copy`, preserving both the cache key and execution identity even when no candidate exists or an advisory rebase is applied. Its callers now pass the context rather than only an execution ID.
- The Codex mapper conditionally emits the body field. `ChatGPTAgent` passes the typed `Option[CacheKey]` and existing `TurnId` explicitly to the client; the client never infers either from arbitrary JSON. `complete` validates both HTTP identities before checking/refreshing credentials. No key means `prompt_cache_key` and `session-id` are absent; `x-client-request-id` still carries the call's exact turn ID, including direct/keyless native completion and legacy text inference. No fallback cache identity or separate tracing UUID is invented.
- The key does not become an instruction, conversation item, tool argument, usage counter, or response metadata. `TurnId` remains independent and unique per model call; legacy prompt-only and direct keyless client calls retain their defaults.
- The same mapped request body is used by provider-request diagnostics and actual transport.
- Cached agents/connections remain stateless with respect to the current session. No global mutable key, session lookup inside the provider, or configuration-bound current session is introduced.

Example outbound field for session `main`:

```json
{
  "prompt_cache_key": "main"
}
```

Generation settings remain in `ProviderGenerateOptions`; conversation cache grouping does not. No session key is added to YAML, `StaticContext`, or a provider constructor.

## Scope and lifetime

| Situation | Implemented behavior |
| --- | --- |
| Model/function loop within one session submission | Same key throughout, independent of request/execution IDs. |
| Later submission or restart/resume of that session | Recomputed from the same ID; same exact value. |
| Title rename, archive metadata, or changed/rebased head | Session key remains unchanged. Actual prefix changes can naturally miss. |
| Fork into a new session ID | Uses the target session ID, not the source's key. |
| Agent/provider/model switch in the same session | Logical session grouping remains stable; no cross-model cache-reuse guarantee. |
| Sessionless branch or one-off invocation | No implicit key. Shared ancestors do not establish session ownership. |
| Trusted internal direct native request | May supply an explicit validated key; absence is valid. |
| Generic OpenAI-compatible Chat Completions | Internal request may carry a key, but the current mapper does not serialize it. |
| Legacy prompt-only inference, transcription, or System One | No new cache-key integration in this slice. |

## Provider compatibility and limitations

### Codex versus generic OAI

Pi's ChatGPT sign-in path sends a session-based `prompt_cache_key`; its retention fields are omitted because that backend rejects them. This is compatibility evidence, not live verification that a particular Yallmo model will hit a cache.

Yallmo's generic OAI configuration can address arbitrary local/proxy endpoints that reject unknown fields. Those request bodies remain unchanged. A future OAI opt-in/capability needs separate approval rather than inference from a display name, model substring, or accounting `providerId`.

### Exact-value implications

- Raw session IDs are sent externally as cache keys and `session-id` on this path, not as the client request ID. Do not treat session names as private secrets.
- The same ID in two stores/workspaces using the same OpenAI organization has the same grouping value. There is no implicit workspace/account namespace. This is routing/accounting grouping, not authentication isolation.
- There is deliberately no universal 64-character validation or Pi-style truncation. Existing `SessionId` permits longer names, and the key preserves them. Native Codex specifically accepts only **1–512 printable ASCII characters with no leading or trailing spaces**, rejecting other values as `YallmoError.InvalidConfig` before auth refresh or provider dispatch. Interior spaces are permitted; controls (including tabs, CR/LF, NUL and DEL), non-ASCII and longer values are rejected. This conservative HTTP-safe policy preserves exact equality rather than relying on header trimming. Ordinary UUID session IDs are unchanged, as are keys longer than 64 characters within this limit. No hashing, truncation, normalization or retry with a substitute key occurs.
- This is a provider-seam restriction, not a change to `CacheKey.from`, `CacheKey.fromSession`, global session-ID validation, storage, or generic OAI semantics. Long/custom/unsafe session IDs can still exist in the host model but may fail on native Codex.
- Fork keys favor distinct session grouping; they may reduce inherited-prefix reuse on routing-sensitive models. No cache state is copied when creating a fork.

### Header semantics: compatibility is not a cache guarantee

OpenAI's [public API request-ID documentation](https://developers.openai.com/api/reference/overview#supplying-your-own-request-id-with-x-client-request-id) describes `X-Client-Request-Id` as caller-selected tracing/support correlation, says **“Make this value unique per request,”** and specifies ASCII and at most 512 characters (otherwise HTTP 400). It supplements the server-generated `x-request-id`; it is not documented as an idempotency key, deduplication token, continuation ID, or cache control. Yallmo now follows the per-call pattern: `x-client-request-id` is the existing `TurnId.value`, generated independently for each new request and shared with inference metadata and debug captures. It is also sent on keyless calls. Host code must allocate a fresh turn ID for each actual new request rather than reuse an old one; the client preserves the supplied identity instead of generating another ID. The sources do not establish enforced duplicate-ID rejection or identical semantics for the distinct ChatGPT subscription endpoint.

Installed **Pi 1.8.0** Codex SSE uses one session value for all three fields. Yallmo deliberately differs for tracing: only JSON `prompt_cache_key` and HTTP `session-id` (hyphen, not underscore) share a session value; `x-client-request-id` uses the per-call turn ID. Neither identity is silently truncated or normalized. Yallmo keeps `originator: yallmo`, `User-Agent: Yallmo`, OAuth `Authorization`, conditional account header and proxy behavior unchanged; it does not impersonate Pi or official Codex. No generic OAI headers change.

Neither header has a documented cache-affinity guarantee in the inspected official sources. The public documented caching control is `prompt_cache_key`, with model-specific behavior; equal values do not guarantee routing affinity or reuse. The latest existing header-only A/B screening had **1/5 baseline versus 3/5 with headers**, weighted cached-input percentages **18.15% versus 54.44%**, across ten attempts. This is weak screening evidence, not proof of causation or guaranteed caching, and not a reason to spoof Pi identity. That experiment used the cache key in both headers; it did **not** measure the newer per-turn client-request-ID policy. Historical experiment records are unchanged; no new live inference was run for this change.

HTTP safety is also separate from cache policy: [RFC 9110 §5.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.5) excludes edge whitespace from field values and identifies dangerous/invalid controls. Native Codex rejects these rather than silently altering an opaque key. The public client-ID format applies to `TurnId.value`: generated IDs are UUIDs, and malformed decoded IDs are rejected before auth/dispatch. The existing 512-character printable-ASCII/no-edge-space policy is retained for `CacheKey` as a conservative local session-header restriction, not a documented OpenAI `session-id` limit. Global key, turn-ID codec, and storage semantics are unchanged; subscription-backend enforcement is not live-verified.

### Retention and prefix stability remain separate

No `prompt_cache_retention`, `prompt_cache_options`, warming, implicit retry/fallback, or prompt reordering is added. A key groups requests; it does not select a TTL, enable/disable caching, or guarantee a hit. Omitting it does not disable OpenAI's automatic caching.

Current Codex rendering sends current guidance as top-level `instructions`. Pi uses leading developer input for reusable guidance on newer models, whose top-level instructions can be appended after input and billed uncached. That remains a separate rendering investigation. A key cannot repair an unstable/ineligible prefix.

Actual reuse is still measured by returned `cached_tokens`, not by the presence of a key. Two calls with the same key remain two calls with different `TurnId`s. No predecessor or unexpected cache miss can be inferred from key equality alone.

## Accounting and compatibility

`InferenceMetadata`, stored message envelopes, hashes/parents, `UsageSummary`, storage interfaces, and wire protocol DTOs are unchanged. No ledger, key table, session-ref migration, background state, summary query, accounting cursor, or retracted Phase 2B/2C integration is introduced. Session keys need no independent persistence.

`AgentExecution.run` is private to orchestration but gains an argument. Internal custom execution implementations/tests are updated; external code cannot construct executions or call that entry point. The public optional additions to `RunContext` and `AgentTurnRequest` preserve existing ordinary construction/copy call sites; exhaustive positional pattern matches would need the new field.

## Validation

### Original body-only cache-key slice

The following records the original slice's validation, before adding session headers.

Focused fixture checks cover:

- Opaque type safety, exact session/custom values including long IDs, blank rejection, and context copy/append retention on JVM and Scala.js.
- Model turns, refreshed function contexts, continuation filtering, and final snapshots retaining a key independently of execution/request identity.
- Real configured native adapters with fake HTTP: same-session submissions, sessionless branch/invocation omission, concurrent sessions through one cached adapter, fork target IDs, title rename, head movement, and storage restart.
- Codex mapper field presence/absence, unchanged prompt content after removing the routing field, and absence of retention options; generic Chat Completions bodies remain key-free.
- Existing orchestration stale-work, event, submission, and provider regressions after the internal execution-signature change.

Final post-format validation passed **401 tests**, none failed or ignored:

| Selection | Passed |
| --- | ---: |
| Model JVM: CacheKey and RunContext | 13 |
| Same model suites on Scala.js | 13 |
| Core JVM: native provider/usage, runner identity, managed history, submission/events, execution access, and history-decision helper | 337 |
| Core Scala.js: runner identity, execution access, and history-decision helper | 38 |

`protocol/compile`, `protocolJS/compile`, `server/compile`, `repl/compile`, `webHarness/compile`, and `fabiopinheiroPortfolio/compile` also passed. Exact changed Scala files were formatted, not the whole repository. Final validation log: `/tmp/yallmo-cache-key-final.log`; formatter log: `/tmp/yallmo-cache-key-format.log`.

An independent read-only review found one dropped-context path in the history-decision helper. It was corrected by refreshing the supplied context through `copy`; shared helper tests and managed-history native-request regressions now assert key retention across no-op and rebase scenarios. The final results above include that correction and deterministic overlap of concurrent session requests. Review itself was static, not another independent test run.

These are fixture/compile results, not full-repository or live-provider acceptance. No live/billable inference, staging, commit, deployment, or server restart was performed.

Sources: [OpenAI prompt-caching guide](https://developers.openai.com/api/docs/guides/prompt-caching), [Responses request fields](https://developers.openai.com/api/reference/resources/responses/methods/create), and Pi's `api/openai-responses`, `api/openai-codex-responses`, and `api/openai-prompt-cache` implementations. Pi behavior was checked against installed 1.8.0; upstream `main` can differ.

### Initial native Codex session-header patch (historical)

After the original slice, fake-driver regressions inspect actual `Request.headers` for exact body/header agreement (including UUID, 65-character and 512-character keys), normal native keyless omission, unchanged Yallmo/OAuth/proxy identity, legacy prompt-only and direct keyless compatibility, and rejection of empty/edge-space/control/non-ASCII/513-character values before any HTTP request, including OAuth refresh. Existing configured-adapter fixtures now assert header/body agreement during overlapping sessions, fork/rename/head-move/restart, and sessionless branch/invocation; generic OAI fixtures assert both headers stay absent. Independent `TurnId` assertions remain in place.

Pre-format targeted validation passed **64 tests**. Exact-file scalafmt ran on the four touched Scala files only. Post-format validation passed **96 tests**, none failed or ignored: `OpenAiSubscriptionAuthSuite` (24), `InferenceUsageSuite` (40), `OpenAiCodexSuite` (23), and `OAISuite` (9), using `core/testOnly`. Logs: `/tmp/yallmo-codex-headers-preformat.log`, `/tmp/yallmo-codex-headers-format.log`, `/tmp/yallmo-codex-headers-postformat.log`. No live inference, staging, commit, server restart, or historical benchmark-record edits were performed. Pre-existing staged work remains staged and unchanged; this patch is unstaged. Independent read-only review completed with no actionable findings. Fresh parent acceptance reran the same **96 tests** with no failures or ignores, and `server/compile` plus `repl/compile` passed. Parent evidence: `/tmp/yallmo-codex-headers-parent-acceptance.log`. These checks validate construction, omission, isolation and rejection behavior with fake HTTP; they do not establish live cache effects or a full-repository test result.

### Per-turn client request tracing follow-up

`x-client-request-id` now uses the exact existing `TurnId.value` on every native Codex inference request, including keyless direct completion and legacy text calls. Session grouping remains `CacheKey.value` in `prompt_cache_key` and optional `session-id`; application identity, auth/proxy behavior, generic OAI, retention, payload layout and inference/storage metadata are unchanged. No extra ID is allocated by transport.

Fake-driver regressions check exact header/turn agreement, stable cache grouping with distinct IDs on repeated calls, keyless request tracing, shared-adapter/concurrent turn isolation, and rejection of unsafe decoded turn IDs before auth refresh or dispatch. The earlier session-stable `x-client-request-id` tests/results above are historical, not the current contract. No live requests were made for this follow-up.

Validation for this follow-up: **66 tests** passed before formatting; exact-file scalafmt ran on the three touched Scala paths; **98 tests** passed afterward with none failed/ignored (`OpenAiSubscriptionAuthSuite` 26, `InferenceUsageSuite` 40, `OpenAiCodexSuite` 23, `OAISuite` 9). `server/compile` and `repl/compile` passed. Logs: `/tmp/yallmo-turn-client-id-preformat.log`, `/tmp/yallmo-turn-client-id-format.log`, `/tmp/yallmo-turn-client-id-final.log`. No further live inference, staging, commit or running-server restart was performed; the existing index is preserved. These are fixture/compile results, not a live cache-effect measurement or full-repository certification.
