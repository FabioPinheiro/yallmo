# OpenAI prompt caching, usage calculations, and UI reference

**Status:** Phase 1 best-effort native-response persistence is accepted at `86fe7ab`. Phase 2A pure calculations over caller-selected loaded messages are implemented. Phase 2B persistent totals/origin attribution and Phase 2C automatic dispatch/lineage/cache-rebilling integration were retracted by the user and removed; they are deferred, not hosted elsewhere. Phase 3 message-level protocol delivery into frontend state is verified and accepted after independent review and parent checks; tests/documentation were sufficient and no new summary query or production change was needed. DEBUG inspection and the frontend-only web footer are implemented; terminal status, session details and pricing remain pending. See [current scope and limitations](RECORDED_USAGE.md). Calculations describing latest requests, session lifetimes or cache re-billing below are future requirements unless explicitly covered by that contract.
**Verified:** 2026-12-10 against OpenAI's current API documentation and installed Pi 1.8.0 source.
**Delivery plan:** [Usage persistence and cache UI implementation](OPENAI_USAGE_IMPLEMENTATION_PLAN.md).

## 1. How OpenAI prompt caching works

OpenAI can reuse the model's previously computed key/value (KV) state for an unchanged **prefix** of a request. This is not a cache of assistant answers: new output is still generated. Reuse generally lowers input cost and time to first output.

```text
Request A: [stable instructions + tools + conversation]
Request B: [stable instructions + tools + conversation] + [new input]
            <----------- reusable prefix ----------->   <--- new --->
```

- Matching is based on the rendered prefix, not semantic similarity. Changing early instructions, tool schemas, history, or relevant request settings can invalidate later reuse.
- A request can have a partial hit. Newly appended input is normally uncached, not an unexpected miss.
- Caching is enabled by default on supported OpenAI models, but requires eligible prefix lengths and cache lookup boundaries. Minimum lengths and boundary rules are model-dependent; do not make 1,024 tokens a universal eligibility rule.
- A stable `prompt_cache_key` groups requests and helps routing on earlier models. It is not a substitute for matching content and does not guarantee reuse.
- Expiration, eviction, routing, model changes, and rewritten/compacted history can reduce hits. Caches are not shared across organizations or regional processing boundaries.
- Cached tokens still occupy context and count toward tokens-per-minute limits. Cumulative billed input is not the current context size.

### Retention and Pi configuration

Retention is model-dependent. Earlier-style `in_memory` caching typically survives 5–10 minutes of inactivity, up to one hour. Extended `24h` retention is not a promise of an uninterrupted 24-hour hit. Newer Responses models support `prompt_cache_options.ttl`, currently `30m` or `12h`, with different write rates and refresh rules.

Pi 1.8.0 defaults its retention preference to `short` and normally leaves the provider retention field unspecified. `PI_CACHE_RETENTION=long pi` requests extended retention where supported: its earlier-style Responses mapping sends `prompt_cache_retention: "24h"`, while its explicit-cache-capable mapping sends `prompt_cache_options: { "ttl": "30m" }`. Pi's `long` is therefore **not universally 24 hours**. Check the actual model and provider defaults rather than deriving a TTL from the preference name.

**ChatGPT subscription exception:** Pi's sign-in path can send `prompt_cache_key` but explicitly omits both retention fields because that backend rejects them. Yallmo sends the exact optional `CacheKey.value` (normally the session ID) as JSON `prompt_cache_key` and HTTP `session-id` on native Codex requests; keyless calls omit those two fields. HTTP `x-client-request-id` always uses the existing per-call `TurnId.value`, including keyless calls. This preserves session grouping while providing independent request tracing, without truncation or identity spoofing (`originator: yallmo`, `User-Agent: Yallmo` remain). The native Codex seam validates both HTTP identities before auth/dispatch; the existing conservative 1–512 printable-ASCII/no-edge-space policy for session keys remains provider-local.

OpenAI's [public API client-request-ID guidance](https://developers.openai.com/api/reference/overview#supplying-your-own-request-id-with-x-client-request-id) says **“Make this value unique per request”** for tracing/support and requires ASCII with at most 512 characters. Yallmo uses its existing independent `TurnId` for this per-call header, rather than Pi's session-stable value. It is neither an idempotency key nor a documented cache-affinity guarantee. The previous header-only experiment used session-stable values for both headers and has not measured this newer tracing policy. Public API documentation does not establish the distinct subscription endpoint's duplicate-ID enforcement. Generic OAI bodies/headers and retention options remain unchanged. See [the typed cache-key contract and evidence limitations](OPENAI_CACHE_KEY_DESIGN.md).

## 2. What the response actually reports

The initial data Yallmo must retain is:

```json
{
  "usage": {
    "input_tokens": 24576,
    "input_tokens_details": {
      "cached_tokens": 12288
    },
    "output_tokens": 500
  }
}
```

`input_tokens` includes cached input. Do not add `cached_tokens` to it again.

### Are there more `input_tokens_details` fields?

**Yes.** The current top-level Responses usage schema documents:

| Field | Meaning |
| --- | --- |
| `input_tokens` | Total input tokens, including cache reads and reported writes. |
| `input_tokens_details.cached_tokens` | Input tokens retrieved from cache. |
| `input_tokens_details.cache_write_tokens` | Input tokens written to cache. |
| `input_tokens_details.cache_write_tokens_details.ttl_30m_tokens` | Optional write breakdown for 30-minute retention. |
| `input_tokens_details.cache_write_tokens_details.ttl_12h_tokens` | Optional write breakdown for 12-hour retention. |
| `output_tokens` | Total generated output tokens. |
| `output_tokens_details.reasoning_tokens` | Reasoning subset of output tokens; do not add it again. |
| `total_tokens` | Provider-reported input plus output total. |

Example with additional optional details, using illustrative counts:

```json
{
  "usage": {
    "input_tokens": 24576,
    "input_tokens_details": {
      "cached_tokens": 12288,
      "cache_write_tokens": 4096,
      "cache_write_tokens_details": {
        "ttl_30m_tokens": 4096,
        "ttl_12h_tokens": 0
      }
    },
    "output_tokens": 500,
    "output_tokens_details": { "reasoning_tokens": 200 },
    "total_tokens": 25076
  }
}
```

Availability varies by endpoint/model/backend. In particular, Yallmo's ChatGPT subscription backend must not be assumed to return every public Responses field. Missing/null usage is **unknown**, not measured zero. The initial Yallmo design stores recognized normalized counters only: unknown future wire fields are ignored, not retained as raw JSON. Do not retain the entire response, prompts, credentials, or opaque reasoning just for accounting.

### Chat Completions is a different wire schema

Yallmo also supports OpenAI-compatible Chat Completions. Normalize at the provider seam:

| Canonical meaning | Responses | Chat Completions |
| --- | --- | --- |
| Total input | `usage.input_tokens` | `usage.prompt_tokens` |
| Cached input | `usage.input_tokens_details.cached_tokens` | `usage.prompt_tokens_details.cached_tokens` |
| Cache writes | `usage.input_tokens_details.cache_write_tokens` | `usage.prompt_tokens_details.cache_write_tokens` when supplied |
| Output | `usage.output_tokens` | `usage.completion_tokens` |
| Reasoning subset | `usage.output_tokens_details.reasoning_tokens` | `usage.completion_tokens_details.reasoning_tokens` |

The current Chat Completions prompt breakdown also documents `audio_tokens`, `image_tokens`, and `text_tokens`. Its completion breakdown includes audio/text and accepted/rejected prediction counts. These are endpoint-specific details, not a reason to invent the same fields in the Responses schema. Nested tool-usage objects, such as image generation usage, are separate accounting scopes and must not be blindly added to top-level usage.

### Approved Yallmo representation and persistence

`ModelUsage` represents **one model response/request**. The [implementation plan](OPENAI_USAGE_IMPLEMENTATION_PLAN.md#preserve-source-semantics) contains its proposed Scala definition: eight optional `Long` counters for input, cache reads, output, writes/write tiers, reasoning, and reported total. Missing values are not zero. It has no `availability`, `validationIssues`, or `rawUsage`; no raw copy or calculated totals/percentages are persisted. Phase 2A derives totals/coverage only at read time from selected messages. A provider-reported total is a separate reported fact, not a value populated by our arithmetic.

Attach optional `InferenceMetadata(turnId, executionId, providerId, model, usage)` to the outer `Message(id, data, inference)`, **outside** hashed `MessageData` and model-facing `MessagePayload`. Usage itself is optional when no usable counters were reported. `turnId` identifies one actual call, `executionId` groups calls in one agent-program execution, and optional `providerId` identifies its configured provider connection—not credentials or the external company. Carry these values per request/execution, not via cached mutable current-session state.

Persist metadata alongside its owning message in the existing `objects.jsonl`, as an optional envelope field outside the hashed message value. No separate usage store or attempt-start journal is planned. Attach inference metadata to **one** generated message per response (the first generated/stored message in that order, including reasoning/function-call-only output); other messages from that response, user messages, and ordinary function results have none. Later sums deduplicate by request identity. Single-message and batch replay retain the first stored envelope in both storage and event observations, including when incoming metadata is omitted or differs.

Extract usage from the response/terminal SSE envelope **before output/status validation**. Validate counters during parsing, omit invalid fields, and log safe diagnostics while preserving independent valid measurements and normal assistant-response behavior. A failed/rejected response with no stored owning message has its known usage logged only; do not fabricate conversation content. At submission completion, the remaining unconfirmed journal suffix is checked for metadata even if an earlier metadata-free write prevented the owner from being attempted. These diagnostic logs can repeat a request already logged on a failed write and must not be summed as a ledger. Crashes, interrupted calls, transport failures, and unsuccessful persistence may leave no durable usage record. This best-effort loss is accepted: do not block dispatch for accounting, fail a valid answer solely for accounting, or retry inference to repair it. Totals rebuilt from messages are **recorded-response usage**, not proof of every attempted call or a complete provider bill.

Session attribution, persistent totals, fork/isolation rules and comparable-request ordering/lineage are deferred. Phase 2A only summarizes supplied loaded messages; request/execution IDs alone cannot reconstruct missing historical attribution or continuity. See [recorded usage](RECORDED_USAGE.md).

### Where Pi stores usage

Pi 1.8.0 stores ordinary inference usage in the assistant message inside its session JSONL file:

```text
~/.pi/agent/sessions/--<encoded-project-path>--/<timestamp>_<session-id>.jsonl
```

A session entry has `type: "message"` and a nested assistant `message` containing `provider`, `model`, `usage`, and `stopReason`. Unlike Yallmo's individual message payloads, one Pi assistant message can contain text, thinking, and multiple function calls, giving that response's usage a single owner. Pi also supports standalone `type: "usage"` entries for non-conversation work such as cache warming, and usage on compaction/branch-summary entries. Session statistics aggregate over all stored session entries, including history no longer in model context. These Pi capabilities do not imply that Yallmo implements a standalone usage store or warming.

## 3. Calculation rules

### Provider facts versus derived measurements

Let:

```text
I = current total input tokens
C = current cached/read input tokens
W = current cache-write tokens, when reported
O = current output tokens
P = previous comparable request's total input tokens
```

| Measurement | Calculation |
| --- | --- |
| Cached input | `C`, reported by the provider |
| Uncached input, including writes | `I - C` |
| Ordinary uncached input, excluding writes | `I - C - W`, only when write accounting is known |
| Request hit percentage | `100 × C / I`, when `I > 0` and `C` is known |
| Token total | `I + O`; retain reported `total_tokens` for reconciliation |
| Session hit percentage | `100 × sum(C) / sum(I)` over the same requests, not the average of request percentages |

Validate nonnegative integral counts and relationships before deriving values. Invalid/missing fields must not become negative counters or invented zeros. Retain independent valid measurements: valid input/cache counts still permit a hit percentage when output is missing; invalid optional reasoning/write details must not erase valid core counts. Log reported-total inconsistencies without replacing provider facts or calculated totals. With incomplete cache reporting, show partial coverage or `N/A`; do not present a known subset's ratio as a complete session ratio. After restart, omitted invalid fields cannot be distinguished from fields the provider never supplied; no persisted diagnostic classification is promised.

### Pi's estimated cache-miss calculation

OpenAI does **not** return a `cache_miss` flag or re-billed-token count. Pi infers potential reprocessing by comparing input sizes:

```text
candidateMissedTokens = max(0, min(P, I) - C)
```

Example:

```text
Previous request input:    20,480
Current request input:     24,576
Current cache reads:       12,288
Current uncached input:    12,288
Estimated missed tokens:    8,192 = min(20,480, 24,576) - 12,288
Newly appended input:        4,096 = 24,576 - 20,480
```

The 4,096 new tokens are not counted as a miss. If cache reads were 20,480 instead, uncached input would be 4,096 and the estimated miss would be zero.

This is a **size-based heuristic**, not proof of identical prompt content, a provider failure, or the cause of a miss. Prefix changes and cache lookup granularity can explain some differences. Yallmo should label it **Estimated cache re-billing**.

Pi 1.8.0's counting rules:

1. No previous usable request means no miss: establish the baseline.
2. No positive input means no comparison. A zero-cache request counts only after cache activity was observed previously; current cache-read/write activity also enables comparison.
3. Ignore candidate differences **at or below 1,024 tokens** as noise. This threshold is unrelated to model eligibility minimums.
4. Reset the comparison after compaction or a branch summary. Model switches are not exempt in Pi: they can count as re-billing and get a specific label.
5. Session totals include qualifying misses. Transcript warnings additionally require **at least 20,000 missed tokens OR $0.10 estimated extra cost**, and `notices.cacheMisses` must be enabled.

Pi approximates extra cost using its usage cost buckets:

```text
paidRate = (ordinaryInputCost + cacheWriteCost) / (ordinaryInputTokens + W)
readRate = cacheReadCost / C, or the model catalog read rate when C is zero
estimatedMissCost = missedTokens × max(0, paidRate - readRate)
```

Rates here are per token. This is an estimate, especially with mixed write tiers, changing prices, subscription accounting, or missing rates. Unknown cost must remain `N/A`, not `$0.000`. An idle-gap label describes timing, not a verified expiration reason.

## 4. UI reference: look at Pi's footer

Pi's built-in footer resembles:

```text
↑49.7k  ↓4.5k  R259.1k  CH92.0%  $…       model
```

| Indicator | Scope and meaning |
| --- | --- |
| `↑` | Cumulative ordinary uncached input, excluding separately reported writes. |
| `↓` | Cumulative output. |
| `R` | Cumulative tokens read from cache. |
| `W` | Cumulative reported cache writes, shown when applicable. |
| `CH…%` | **Latest request's** input cache-hit percentage, not cumulative. |
| `$…` | Recorded/estimated cumulative cost, not necessarily an invoice. |

Pi separates `input`, `cacheRead`, and `cacheWrite`; its full prompt volume is their sum. Yallmo's proposed persisted `inputTokens` instead means OpenAI's **inclusive total**. Keep this distinction explicit in normalization and display.

The implemented web footer uses shared model calculations over the loaded transcript plus server-pending headers, with compact counts and an inspectable exact-value/coverage legend. The request-count disclosure, explanatory text and exact values are DEBUG-only; the compact usage/model line stays visible without DEBUG. Its **Last CH** deliberately means the last inference-bearing message in displayed transcript order, not latest dispatch; unknown usage on that message displays `N/A` instead of retaining an older percentage. It labels uncached input as including writes when ordinary input cannot be separated, and adds no RPCs, backend accounting or message-body reads.

The broader Pi-style terminal/latest-dispatch summary remains proposed. Display `CH N/A` for unknown cache usage on the latest recorded request; do not keep showing an old percentage as if it belongs to a newer recorded request with unreported usage. Define latest-request ordering across executions before implementing this view; completion order is not necessarily request order. Calls lost before persistence or logged without a message cannot be reconstructed from Phase 1 storage. Keep exact counts available in details, truncate safely at narrow terminal widths, and preserve model/agent identity. In the web harness, supply readable labels rather than relying solely on symbols or color.

## 5. UI reference: `/session` details

The following supplied Pi example is a reference for the desired information, not Yallmo output. The file path and ID are abbreviated:

```text
Session Info
  File: <local Pi session JSONL>
  ID: <session ID>

Messages
  Total: 35
  User: 1
  Assistant: 13
  Tools: 20 calls, 20 results

Tokens
  Input: 308,792
    Cached: 259,072 (83.9%)
    Uncached: 49,720
  Output: 4,539
  Total: 313,331

Cache Warming
  Mode: off
  Status: Inactive (cache warming disabled)

Cost
  Total: $0.000
  Cache Re-billed: 9,023 tokens, 1 miss
```

Interpretation:

- Token totals sum repeated model requests; 308,792 is not one prompt's context size.
- `259,072 / 308,792 = 83.9%` is the session-wide input hit percentage.
- 49,720 uncached tokens include new input and reprocessed old input.
- 9,023 re-billed tokens are Pi's inferred subset, not an OpenAI field. One miss means one qualifying comparison, not one request with any uncached input.
- `$0.000` is Pi's recorded/rounded cost; it does not establish a zero provider charge.
- Message counts and model-request counts are different: one response can produce several messages or only function calls.

### Proposed Yallmo details

Keep session identity, message role counts, tool calls/results, token totals, cached/uncached split, session hit percentage, usage coverage, estimated re-billing, and cost provenance. Add a **recorded** model-request count so users can understand repeated input billing; do not label it as a complete count of all attempts.

Current Phase 2A summaries cover only messages explicitly selected and loaded by their caller, deduplicated by request ID before configured-provider/model grouping. They do not determine origin or session-lifetime spending. Session attribution, off-head accounting, fork inheritance and sessionless scope integration are deferred; do not infer them from current ancestry.

Phase 1 summaries cannot recover failed/rejected calls whose usage was logged only, crash-lost responses, or unsuccessful message writes. State this limitation rather than promising all usage survives head changes, restarts, or failed publication. A successfully stored off-head message can still retain its metadata; session publication is not an independent usage-persistence operation.

Do not expose a server filesystem path to remote clients merely to imitate Pi's `File` line. Use a safe storage-kind/reference or omit it. Show cost as unavailable until pricing is supported. Show warming as `Not implemented` until Yallmo actually supports it; Pi's default warming behavior is not a Yallmo feature.

Pi 1.8.0 supports `cacheWarming: off | streaming | idle`, with `idle` its default and up to 30 minutes between runs. It requires a declared model lifetime and an estimated $0.05 benefit. Warming consumes tokens/cost but is not conversation content. Future Yallmo warming will need a separate non-conversation usage-record design rather than fabricated assistant messages; the initial message-metadata design does not supply that storage.

Yallmo's existing `/session` commands list/resume sessions; a detailed view must extend that grammar without silently replacing those operations.

## 6. Sources and implementation landmarks

Official references (schemas and prices can evolve):

- [OpenAI prompt caching](https://developers.openai.com/api/docs/guides/prompt-caching)
- [Responses API usage schema](https://developers.openai.com/api/reference/resources/responses/methods/create)
- [Chat Completions usage schema](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)
- [OpenAI pricing](https://developers.openai.com/api/docs/pricing)

Pi source references, checked against installed 1.8.0 rather than assuming `main` is identical:

- [OpenAI request/cache mapping](https://github.com/earendil-works/pi/blob/main/packages/ai/src/api/openai-responses.ts)
- [Responses usage normalization](https://github.com/earendil-works/pi/blob/main/packages/ai/src/api/openai-responses-shared.ts)
- [Cache-miss inference](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/src/core/cache-stats.ts)
- [Footer](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/src/modes/interactive/components/footer.ts)
- [Session details and warning thresholds](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/src/modes/interactive/interactive-mode.ts)
- [Session file format and usage entries](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/session-format.md)
- [Assistant message and usage types](https://github.com/earendil-works/pi/blob/main/packages/ai/src/types.ts)
- [Session persistence](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/src/core/session-manager.ts)
- [Session statistics](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/src/core/agent-session.ts)
- [Settings and warming](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/settings.md)
