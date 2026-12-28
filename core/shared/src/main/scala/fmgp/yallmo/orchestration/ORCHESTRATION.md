# Agent orchestration

`fmgp.yallmo.orchestration` is a bounded, model-directed agent loop. An `AgentInstance` proposes a decision;
`AgentRunner` validates and executes tool actions. Application flows that do not need model-selected actions
should use ordinary named ZIO methods, not a second workflow interpreter.

## Ownership

| Component | Responsibility |
| --- | --- |
| `Agent` / `AudioAgent` | Named adapter performing one `AgentTurnRequest` → `AgentTurnResponse`; never executes tools |
| `OAIAgent` / `ChatGPTAgent` | Canonical validation, provider-specific mapping, and turn diagnostics |
| `OAILlmProvider` / `OpenAiCodexClient` | Provider inference and HTTP completion; neither is an `Agent` |
| `NativeFunctionAgent` | Assemble native requests, preserve continuations/call IDs, and propose decisions |
| `AgentRunner` | Capability checks, schema validation, approval guards, execution, budgets, and repetition |
| `AgentCatalog` | Lazy adapter/provider construction and complete executable-agent caching with configured policy |
| `ResolvedAgent` | One immutable generation containing the bound program, effective context and executable tools |
| `Orchestrator` | Public agent/session persistence API and blob ingestion/reads |
| `Storage` | Internal session/message/blob persistence; no agent resolution or execution |

Configuration and authorization are described in [Capabilities architecture](../../../../../../../docs/Capabilities_Architecture.md).

## End-to-end flow

```mermaid
flowchart TD
    Request[User task and prior RunContext] --> Runner[AgentRunner]
    Runner --> Policy[Resolve configured capabilities]
    Policy --> Program[NativeFunctionAgent]
    Program --> Adapter[Agent.turn: one provider request]
    Adapter --> Decision{AgentDecision}
    Decision --> Final[FinalAnswer: return AgentTurnResult]
    Decision --> Actions[Actions in declaration order]
    Actions --> Validate[Authorize and validate arguments]
    Validate --> Execute[Trusted tool implementation]
    Execute --> Record[Append linked results to RunContext]
    Record --> Program
```

A native tool-only response has no fabricated empty assistant message. Function-call requests and outputs retain their
call IDs, provider item IDs, arguments and declaration order. `AgentTurn.output` is the single ordered sequence of
newly generated messages: interleaved assistant text, reasoning/continuations and function calls are stored unchanged
and rendered in that order on subsequent provider requests. Only `AgentResult.text` may combine assistant text.
Inference metadata is attached once to the first generated/stored message, even when it is reasoning or a call;
other response messages and function results have none. Existing histories are not rewritten.

Before persistence/execution, output calls must match executable actions by ID, name, exact arguments and order,
with unique non-blank IDs not already used in active history. The runner does not append native calls twice.
Decision-only programs without output calls still get host-prepared calls appended after their generated output.

## Core contracts

A decision-making program implements `AgentInstance[R]`. Its `configuredContext` hook validates/filters capabilities
before inference or actions run; `next` returns a proposed turn:

```scala
trait AgentInstance[R] {
  def id: AgentId
  def capabilities: AgentCapabilities
  def configuredContext(context: StaticContext[R]): ZIO[R, YallmoError, StaticContext[R]]
  def next(task: AgentTask, context: StaticContext[R], history: RunContext): ZIO[R, YallmoError, AgentTurn]
}

final case class AgentTurn(
    output: Seq[MessagePayload],
    decision: AgentDecision,
    inference: Option[InferenceMetadata] = None
)

enum AgentDecision {
  case FinalAnswer(text: String)
  case Actions(actions: Chunk[LlmAction])
}

enum LlmAction {
  case CallExternalFunction(call: ExternalFunctionCall)
}
```

This is a deliberate source-level change: `output` replaces the partitioned `assistant`/`additionalMessages`
case-class fields (including `copy`/pattern matching). A derived first-`assistant` view and legacy two/three-argument
constructors remain for decision agents; they do not store a second representation. Invocation still produces one
final-answer payload, not a multi-message native transcript.

`AgentRunner.execution` builds an opaque handle for `Orchestrator.submit`, which supplies managed history and owns
persistence. `AgentRunner.invocation` builds a single-message handle for `Orchestrator.invoke`, not a model/tool loop. A non-LLM program can propose these values directly for deterministic
policies/tests; it need not construct a provider request.

## Context and capabilities

- `StaticContext[R]` contains the system prompt, function definitions, tool groups and skills.
  `.functions` is the flat `FunctionToolDefinition` catalog; `.tools` contains `ToolDefinition`s exposing
  `name: ToolKey` and `functions: Set[FunctionToolDefinition]`.
  Each callable has a distinct `FunctionKey`. Tool-group and function allowlists are conjunctive.
- `RunContext` contains ordered `MessagePayload` values, not persisted envelopes. Appends produce a new context while preserving execution identity. Construction requires an explicit `executionId`: `Some(existingId)` for execution, or `None` for contextless/idle snapshots; `messages` still defaults to `Vector.empty`.
- Omitted capability allowlists inherit the application's catalog; explicit empty lists disable a category.
- Native program and configured adapter restrictions intersect. Direct configured-adapter requests also filter tools.
- The runner requires both an effective advertised definition and a registered implementation before execution.

`FunctionApproval.guard` can add human/policy approval around an authorized tool. Allowlists and approval are not a sandbox;
trusted Scala implementations retain their own permissions and resource-safety responsibilities.

Retrievers and automatic context extensions are no longer part of orchestration. Historical `RagResult` messages
remain readable, but cannot trigger retrieval. The standalone local RAG library is independent.

## Native requests and blob readers

`NativeFunctionAgent.bind(adapter, orchestrator.readBlob)` explicitly binds a resolved adapter and its read-only blob
function. The REPL supplies this binding. Direct `Orchestrator.turn` calls replace the request's reader with the
orchestrator's Storage reader. Direct adapter callers can supply `AgentTurnRequest.readBlob`; its default is
`Blob.unavailable`, so audio cannot be sent without an available reader. The function is not serialized request content.

Audio is `MessagePayload.AudioAttachment(blobId, format, description)`, not inline bytes. OAI resolves full blobs,
rejects missing/empty/oversized content, and base64-encodes bytes for HTTP. Audio diagnostics are constructed from
references before wire encoding; accidental inline-audio request capture is refused. Captures are therefore not exact
audio wire bodies. Credential and continuation-ciphertext protections remain in place; prompt/tool/transcript text can
still be sensitive.

`ChatGPTAgent` rejects unsupported audio before authentication/network access. Audio capability is an adapter property,
not proof that a particular configured endpoint/model accepts it.

## Persistence and attachment ingestion

Generated output uses a separate blob-before-message path. `AgentTurnResponse.blobs` flows through `AgentTurn.blobs`;
`messagesWithCalls` rejects duplicate or unreferenced generated blobs. The runner calls the orchestrator-owned
`ManagedHistory.appendGeneratedAt`, which stores blobs before accepting/publishing their referencing output. Histories
without blob storage fail closed. Failure/cancellation may leave orphan blobs, but cannot publish dangling generated
attachments. `TtsAgent` uses this path for ordinary session turns: it speaks only the last User/Assistant text, ignores
earlier history without deleting it, and ends with an `AudioAttachment`, not an empty Assistant. Direct invocation
continues to accept only literal User text through its `InvocationOutput` blob envelope.

`Orchestrator` exposes ordinary message `append`, `readBlob`, and `appendWithBlobBytes` / `appendWithBlobStream` /
`appendWithBlobWriter`. The message must contain exactly one blob ID for these ingestion methods. The caller allocates
that ID before storage. Orchestrator appends the immutable message reference first, buffers produced bytes in memory,
then submits one full `Blob` to Storage. This is not provider audio streaming; finite input must fit in memory and callers
must bound it. A reference may be visible while its blob is still missing.

After successful message persistence, failed/interrupted/defective producers still store bytes collected so far, then
propagate their outcome if blob storage succeeds. Message and blob appends are not transactional. Duplicate IDs are
rejected without replacing existing content; an already-appended message is not rolled back.

Filesystem messages live in `objects.jsonl`; raw blobs live in `blobs/<uuid>`. Session refs retain complete immutable
message envelopes and parent-linked lineage. Message hashes cover references, not blob contents. There is no blob
lifecycle/completeness/integrity metadata, automatic cleanup, or legacy inline/redacted-audio decoder. Failed filesystem
writes and overlapping reads may expose partial bytes.

Exactly one Storage service owns each filesystem root. Callers must serialize message/session mutations across the
whole root, not just within a session; StorageFS has no internal writer lock. This matters before introducing parallel
sessions/workers. Durable session persistence belongs to Orchestrator, not to the runner's in-memory loop.

## REPL voice is a separate application flow

The REPL-local `Transcriber` invokes an ordinary configured audio agent, independent of chat selection. It stores audio
in a generated transcription session before one fresh tool-free turn, then appends a valid assistant transcript before
offering text to the editable draft. Failure leaves stored audio intact. Draft discard does not delete recordings.
The active chat session/head/context is unchanged; no transcription exchange is implicitly imported into later chat or
voice requests. See [REPL voice](../../../../../../../docs/REPL.md#voice-input-lifecycle).

## Legacy JSON-decision protocol

`LlmDecisionAgent` remains a compatibility path. It renders context, calls `LlmProvider.inferenceWithText`, and decodes
text with `AgentDecisionCodec` / `JsonAgentDecisionCodec`. It does not resolve audio: audio history produces a logged
`SYSTEM ERROR: decision agents do not support audio input` marker and inference continues without bytes or metadata.

The JSON codec requires one object, without Markdown. Examples:

```json
{"finalAnswer":"The final response for the user."}
```

```json
{"actions":[{"kind":"call_external_tool","toolKey":"current-time","arguments":{}}]}
```

Deprecated provider-owned tool loops remain compatibility APIs; new tool-executing callers should use
`Agent` / `NativeFunctionAgent` / `AgentRunner` so configured policy and trusted execution remain on the path.

## Guardrails and verification

`AgentBudget` bounds model turns, action count, and total timeout. Actions execute sequentially. Tool failure, denial,
unknown tools, and malformed arguments become linked error outputs where applicable. Expected errors use `YallmoError`.

Offline verification from the repository root:

```bash
sbt --batch ';model/test;core/test;repl/test'
```

Tests cover protocol/mappers, configured policy, linked action ordering/recovery, persistence/blob lifecycle boundaries,
and REPL isolation/draft behavior. Automated fixtures are not evidence of real microphone, browser playback, or remote
provider audio compatibility. Compaction, a typed durable run-event stream, and parallel tool execution remain separate
future work.
