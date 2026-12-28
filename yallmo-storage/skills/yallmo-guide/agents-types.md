# Agent types

## Overview

- **TtsAgent** — Speech-output agent reading only the last text message in a session turn, or literal User text in direct invocation, and persisting a WAV AudioAttachment.
- **EchoAgent** — Returns the latest user text unchanged after a fixed `ECHO: ` prefix.
- **StreamingTranscriberAgent** — Converts live audio into transcription events using a streaming-audio provider.
- **OAIAgent** — Executes native model turns through an OpenAI-compatible provider, including supported audio inputs.
- **ChatGPTAgent** — Executes native model turns through a shared ChatGPT subscription connection.
- **HumanAgent** — Suspends a turn until a human supplies the reply through the REPL terminal.
- **NativeFunctionAgent** — Adapts native text/function-call responses into runner decisions; an orchestration component, not a YAML agent type.
- **LlmDecisionAgent** — Uses a decision codec to turn an LLM text response into a runner decision; not a YAML agent type.
- **SystemOneDecisionAgent** — Evaluates typed, closed-schema questions for host policy; a draft decision component, not a YAML agent type.

## TtsAgent

- Implemented in `core/jvm/src/main/scala/fmgp/yallmo/orchestration/TtsAgent.scala`.
- Requires exactly one `LocalTts` provider and a nonblank `config.voice`; YAML accepts singular `providerId` or plural `providerIds`, never both.
- Ordinary session turns (including `turn.submit`) synthesize only the final `User` or `Assistant` text. Earlier history is ignored for synthesis, not deleted. Missing/non-text final input is rejected without falling back to older text. Direct authorized `agents.invoke` still accepts only literal `MessagePayload.User(text)`.
- The whole bounded input (500 code points/8192 encoded request bytes) reaches shared `TtsService.synthesize`; no JSON-in-text, pagination or silent first-sentence truncation.
- Generated blobs travel through `AgentTurnResponse`/`AgentTurn`; the runner validates unique output references and orchestration stores WAVs through `ManagedHistory.appendGeneratedAt` before publishing referencing messages. Audio-only turns finish without an empty Assistant message; the legacy text result is empty.
- Orchestration persists the accepted input, then the validated complete WAV before publishing the child `AudioAttachment`; response author is the configured agent. Download through `blobs.read`. Failures may retain accepted input but never publish bogus audio. Direct invocation leaves session heads unchanged; failed session turns may retain the accepted prompt as their head.
- Not an LLM or audio-input agent. Does not execute tools. Agent selection is independent of the ordered top-level `tts` list used for ephemeral manual Read (`speech.synthesize`); either path works without the other being configured.

## EchoAgent

- Implements `Agent[Any]` in `core/shared/src/main/scala/fmgp/yallmo/agents/EchoAgent.scala`.
- Finds the latest `MessagePayload.User`, ignoring assistant messages, instructions and context.
- Returns one assistant message containing `ECHO: ` followed by the exact text, preserving whitespace and Unicode.
- Empty user text is valid; missing user text fails with `InvalidMessage`.
- Needs no provider, model or filesystem; the configured program denies tool calls and has no mutable state.

## StreamingTranscriberAgent

- Implemented in `core/shared/src/main/scala/fmgp/yallmo/agents/StreamingTranscriberAgent.scala`.
- Requires exactly one streaming-audio provider; configuration supplies default language and audio-retention policy.
- Forwards the audio stream with the requested language override or configured default; returns provider events.
- Does not retry or replay microphone input, persist recordings itself, or create chat messages.
- Runs through the audio workflow; ordinary chat-turn execution is rejected.

## OAIAgent

- Implemented in `core/jvm/src/main/scala/fmgp/yallmo/provider/oai/OAIAgent.scala`; requires one OAI provider.
- Validates the assembled native request and resolves referenced audio blobs when present.
- Maps the request to Chat Completions, delegates communication to the provider, then parses the response.
- Returns assistant text/function-call payloads and a stop reason; actual audio support depends on endpoint/model.
- The shared runner executes permitted tool calls and controls subsequent turns; the adapter does not execute tools.

## ChatGPTAgent

- Implemented in `core/jvm/src/main/scala/fmgp/yallmo/provider/openai/ChatGPTAgent.scala`; requires one ChatGPT provider.
- Resolution customizes permitted tool wiring and binds default Scalamode services when that function is available.
- Validates/maps a native turn to the Codex Responses protocol, delegates completion, and parses the response.
- Passes the optional typed `CacheKey` per call: native Codex sends its exact value as `prompt_cache_key` and `session-id`, omitting those when absent. `x-client-request-id` always carries the existing per-call `TurnId.value`, including keyless calls, matching OpenAI's request-tracing guidance. Provider-local HTTP-value validation runs before auth/dispatch; no current-session state is retained by the shared connection. See the [cache-key contract](../../../docs/OPENAI_CACHE_KEY_DESIGN.md). Generic OAI is unchanged.
- The shared connection owns OAuth, HTTP inference and wire-body capture; the adapter handles turn mapping and adds the normalized response summary without replacing the original body.
- Returns text, reasoning continuations and function calls; audio input is unsupported and tools run in the runner.

### Provider debug body capture

OAI and Codex connections capture requests at the HTTP boundary and responses before validation. Request files contain
only the redacted `payload` (including configured cache keys); audio requests keep blob references, not inline recording
bytes. Response files use `raw`: JSON bodies directly, or ordered SSE event arrays with parsed `data`, event names and
optional `id`/`retry` fields. Repeated events, usage and provider-specific fields are not truncated. Comments/unknown SSE
lines are retained as `otherLines`; non-JSON data (including `[DONE]` and malformed/error text) stays text. Wire whitespace
and framing are not retained. Native adapters add their response summary while retaining `raw`. Raw response data is
private and unredacted, including sensitive provider continuations. HTTP headers are not captured. Sensitive-workflow
suppression and best-effort capture remain in force. Failed/unmappable responses retain their raw capture; Codex also
keeps bounded/redacted failure evidence.

## HumanAgent

- Implemented in `repl/src/main/scala/fmgp/yallmo/repl/HumanAgent.scala`; supplied by the REPL, not configured in YAML.
- Publishes a pending turn through `HumanTurnChannel` and waits on its reply promise.
- The terminal retains control of commands, editing and cancellation while the human composes the response.
- Returns the entered text as one assistant message with a normal stop reason; no inference is performed.
- A registered user identity alone is authorship metadata, not an executable `HumanAgent`.

## NativeFunctionAgent

- Implemented in `core/shared/src/main/scala/fmgp/yallmo/orchestration/NativeFunctionAgent.scala`.
- Prepares native input from conversation payloads and effective instructions, tools and skill metadata.
- Calls a bound agent adapter with the selected model and generation settings.
- Rejects truncated or filtered output before executing actions. Otherwise, function calls become runner actions; without calls, only nonblank assistant text outside `Commentary` contributes to `AgentDecision.FinalAnswer`. A phase alone does not stop the loop.
- Retains the complete native response as one ordered `AgentTurn.output` sequence, including interleaved assistant text, reasoning continuations and calls; stored messages and subsequent model history keep that order. Existing histories are not rewritten.
- The first generated/stored message owns optional inference metadata once; other response messages and function results have none.
- The runner validates output/action correspondence before execution, materializes only decision-only calls, and enforces authorization and budgets. Single-message invocation remains a final-answer contract.

## LlmDecisionAgent

- Implemented in `core/shared/src/main/scala/fmgp/yallmo/orchestration/AgentInstance.scala`.
- Renders the task, conversation and available functions into a text prompt with codec-specific instructions.
- Calls `LlmProvider.inferenceWithText`, then passes the response through `AgentDecisionCodec`.
- Returns the response and decoded decision to the runner; tool execution remains outside this component.
- Does not support audio input; it is constructed in code rather than selected through `AgentCatalog` YAML.

## SystemOneDecisionAgent

- Implemented in `core/shared/src/main/scala/fmgp/yallmo/orchestration/SystemOneDecisionAgent.scala`.
- Derives typed questions from supplied state and constructs a schema-backed `SORequest`.
- Delegates evaluation to `SOMProvider` and returns typed `SOAnswer` decision data.
- Deterministic host policy interprets the answers; this component neither chats nor executes tools.
- It is a draft component, not an `AgentRunner` participant or a configurable YAML agent type.

## Configuration and shared execution

- `AgentCatalog` recognizes TtsAgent, EchoAgent, StreamingTranscriberAgent, OAIAgent and ChatGPTAgent as `agentType` values; map keys name agent instances.
- For example, `agents.Echo.agentType: EchoAgent` selects the echo program, not a provider or profile.
- Native adapters currently select protocol integrations; their names do not make a persona/profile a different program.
- `ProviderFreeAgentProgram` adapts Echo text replies into final decisions and denies direct tool invocations.
- `AgentRunner` owns tool execution and limits; orchestration owns conversation persistence. On managed batch failure the runner preserves acknowledged results, marks a possibly executed call `ToolOutcomeUndetermined` and unstarted calls `ToolSkipped`. This is best effort against the expected parent, not a rollback. Cancellation waits for worker cleanup before closing the journal. Nothing synthesizes historical results after a restart.
- Successful `readSkill` calls warn when an exact main/section reference is already present in the current `RunContext`. Reads still return their contents normally. Only references are logged; failed reads do not emit duplicate-read warnings, and the runner retains no cross-context loaded-skill cache.
