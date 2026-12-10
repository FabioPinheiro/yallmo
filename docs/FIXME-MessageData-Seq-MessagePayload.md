# FIXME: store an ordered sequence of payloads in MessageData

**Status:** future refactor proposal; direction agreed during usage-accounting review, not implemented.
**Scope:** record why the current message granularity should change, the proposed shape, and the work required before adopting it. This document does not authorize an automatic storage migration or change the completed Phase 1 behavior.

Related documentation:

- [Model usage implementation plan](OPENAI_USAGE_IMPLEMENTATION_PLAN.md)
- [OpenAI prompt cache and usage reference](OPENAI_PROMPT_CACHE_AND_USAGE.md)
- [Agent types and execution flows](../yallmo-storage/skills/yallmo-glossary/agents-types.md)

## 1. The distinction we need to preserve

One **model API call** produces one **model response**. That response can contain several ordered output items: reasoning, assistant text, and one or more function-call proposals. It has one provider-reported usage measurement covering the whole request/response, not one measurement per output item.

A **function execution** is different: trusted runner code executes a proposed function and records its result. A function-call proposal is model output; the corresponding function result is not another model response. One response can propose multiple function calls, and their results can lead to another model API call.

The proposed message meaning is **one conversation event**, such as one user submission, one model response, or one function result. A payload is an ordered part of that event. This is a proposed refinement of the stored-message model, not a claim that the current implementation already has this grouping.

## 2. Current implementation and its mismatch

Today, `MessageData` contains exactly one payload:

```scala
final case class MessageData(
    agentId: AgentId,
    parentId: Option[MessageId],
    timestamp: Instant,
    payload: MessagePayload
)
```

In memory, `AgentTurn` already retains one ordered output sequence and optional inference metadata:

```scala
final case class AgentTurn(
    output: Seq[MessagePayload],
    decision: AgentDecision,
    inference: Option[InferenceMetadata] = None
)
```

The orchestrator splits that output into individual stored messages. Each receives its own timestamp, content address and parent link. The first generated message alone carries the response's inference metadata on the outer `Message` envelope. Later items and ordinary function results have no inference metadata.

This works for best-effort token totals, but introduces a conceptual mismatch:

- A single model response becomes several stored messages.
- Response-level metadata is attached to one selected item, even though its usage covers all output items.
- The metadata owner can be a reasoning item or function-call proposal, not necessarily assistant text.
- Parent links express conversation ancestry, not explicit response membership. The original grouping is not guaranteed to be reconstructable from them.
- Message counts can look like response/request counts even though they measure different things.

**Ordering is already fixed.** Current native output retains provider order through storage and subsequent request rendering. There is no positional metadata-owner selector. This proposal must preserve that improvement, not revive the old text/reasoning reordering or add another ownership index.

## 3. Proposed representation

Store an ordered, nonempty sequence of payloads in each message:

```scala
final case class MessageData(
    agentId: AgentId,
    parentId: Option[MessageId],
    timestamp: Instant,
    payloads: Seq[MessagePayload]
)

final case class Message(
    id: MessageId,
    data: MessageData,
    inference: Option[InferenceMetadata] = None
)
```

The collection type is provisional. Use a nonempty collection or validate nonemptiness at trusted construction and decoding. Do not silently accept empty conversation events.

For native model output, all accepted output items from one response become one message, in their original order. Its single inference record belongs to that entire message. Keep inference outside hashed `MessageData`: usage and correlation are metadata, not model-facing payload content.

A sequence is not permission to mix arbitrary events. Define valid combinations: a model response can contain reasoning, assistant text and function-call proposals; it must not absorb a user submission or a later function result. Grouping belongs at the response/event acceptance seam, not at every arbitrary bulk-storage or history-append call.

### Example: two model calls, two function executions

```text
Message 1 — user submission
  payloads: [User("Check both files")]
  inference: None

Message 2 — model response to API call A
  payloads:
    - Reasoning(...)
    - Assistant("I will inspect both files.")
    - ToolCall(function A)
    - ToolCall(function B)
  inference: Some(metadata for request A)
  parent: Message 1

Message 3 — result of function A
  payloads: [ToolOutput(function A)]
  inference: None
  parent: Message 2

Message 4 — result of function B
  payloads: [ToolOutput(function B)]
  inference: None
  parent: Message 3

Message 5 — model response to API call B
  payloads: [Assistant("Here is the result.")]
  inference: Some(metadata for request B)
  parent: Message 4
```

There are five stored conversation events, two model API calls, two inference records, and two function executions. Function-call-only responses are still valid: their payload sequence contains calls without a fabricated empty assistant text item.

The response message identifies the event; each function's existing call ID still identifies the individual proposed/executed call. Multiple calls in one message must not collapse their identities or execute more than once.

## 4. Why this is worth improving later

- **Natural metadata ownership:** one model response has one message and one optional inference record. No individual output item must be chosen as a storage carrier for the group's metadata.
- **Durable response grouping:** restart preserves which ordered items came from the same response, rather than relying on adjacency or inference from parent links.
- **Faithful ordering:** text, reasoning and function calls remain interleaved exactly as accepted from the provider.
- **Clearer identity:** one content address covers the complete ordered response. Its parent is the preceding event, not another fragment of the same response.
- **Better counting semantics:** details can distinguish conversation events, payload items, model requests and function calls/results explicitly.
- **Simpler later accounting inputs:** pure model logic can inspect response-level records directly instead of interpreting the current first-item metadata convention.

This does not make accounting exact. Missing usage is still unknown; a crash or unsuccessful persistence can lose a response; rejected responses without a stored message remain log-only under the current policy. Grouping also does not determine session attribution, fork spending, execution ordering or cache continuity by itself. Retain request IDs for deduplication and execution IDs for correlation.

## 5. Storage and hash compatibility must be designed first

`MessageId` currently hashes the serialized `MessageData`. Changing `payload` to `payloads` changes that serialized representation even for a singleton sequence.

**Do not rename the field in existing JSON in place.** That would invalidate message hashes, descendant parent links and session references. The existing message decoder verifies IDs against serialized data, so merely accepting both field names is not a complete compatibility solution.

Before implementation, choose and test one explicit strategy:

1. A versioned storage/hash contract that reads and verifies legacy records using their original representation without rewriting their identities, while supporting the new representation; or
2. An explicit, offline migration into a separate destination, with backups, recomputed IDs, descendant references, session heads and any other message-ID references.

Reading an old single payload as a singleton view does not prove that adjacent legacy messages formed one response. Do not invent historical grouping based only on adjacency, the latest user message, timestamps, or the presence/absence of inference metadata. Preserve singleton legacy events unless reliable provenance supports a deliberate grouping migration.

The exact strategy is unresolved. Existing histories must remain safe while the proposal is deferred.

## 6. Implementation areas to revisit

Keep domain rules and pure projections in the **model module** wherever possible. Orchestration should supply effects and trusted persistence, not duplicate grouping/calculation rules.

- **Message model/codecs:** plural payload representation, valid event combinations, nonempty validation, hash/version handling, and `Message`/`MessageMaybe` serialization.
- **Runner/orchestrator:** accept one ordered response event, attach inference once to its envelope, and preserve explicit function execution/result events. Do not accidentally turn a bulk append of unrelated events into one message.
- **Provider rendering:** flatten message payloads explicitly, preserving both event order and order inside each event. Never serialize inference metadata into model requests.
- **Function validation:** enumerate every proposed call and result inside events; retain exact IDs, names, arguments, authorization, approvals, budgets and once-only execution behavior.
- **History manipulation:** define event granularity for ancestry, fork, rebase, continuation filtering and pruning. Removing one reasoning item from a grouped immutable response is not a simple metadata edit; any rewritten content needs the appropriate new identity and retained request provenance.
- **Roles and counts:** decide how a grouped model response is classified when it contains reasoning/text/calls. Do not derive its event role blindly from its first payload. Count payloads and function calls/results separately from messages and recorded model requests.
- **Connected protocol/clients:** coordinate snapshots, events, inventory, pagination, rendering and inspectors with the changed message shape. The single-message invocation interface need not become a multi-message response interface merely because a message can contain multiple parts; define its supported payload combinations explicitly.
- **RunContext:** the separate proposal to retain full messages can benefit from grouped events, but is not implemented by this document. Current context still holds payloads and requires an explicitly supplied optional execution ID.

## 7. Decisions and acceptance checks for the future work

Before starting, resolve:

- Nonempty collection versus validated `Seq`, and valid payload combinations for each event kind.
- The exact event-grouping seam for native responses and non-native agent decisions, including partial/incomplete responses.
- Legacy storage/hash compatibility and any offline migration procedure.
- Whether partial payload selection is supported by history operations, and how it preserves response provenance without duplicating recorded usage.
- Grouped-message role semantics and separate event/payload/request/function counts.

Required evidence includes:

- One fake model API call with mixed reasoning/text/multiple function calls persists as one ordered message with one inference record and survives restart.
- A second API call produces a separate response message and request identity.
- User submissions and individual function results remain distinct events without fabricated inference.
- Function-call-only output works; interleaved output is neither merged nor reordered; calls execute once and results correlate correctly.
- Empty/invalid event combinations are rejected safely, and normal inference failure/logging behavior is preserved.
- Provider request projection preserves output parts and order without exposing usage/correlation metadata.
- Legacy records, hashes, parent links and session heads follow the chosen compatibility strategy, including fork/rebase and protocol round-trips.
- Request-ID deduplication prevents inherited/copied response metadata from becoming another charge.

**Delivery rule:** this is future structural work, not an unchecked extension of the completed usage-persistence slice. Keep the current implementation working, then introduce the grouped-message representation through a separately scoped and validated change.
