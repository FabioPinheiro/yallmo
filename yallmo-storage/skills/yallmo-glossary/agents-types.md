# Agent types

## Overview

- **EchoAgent** — Returns the latest user text unchanged after a fixed `ECHO: ` prefix.
- **FolderStructureAgent** — Reviews workspace names, writes a described tree and increments a persisted review counter.
- **StreamingTranscriberAgent** — Converts live audio into transcription events using a streaming-audio provider.
- **OAIAgent** — Executes native model turns through an OpenAI-compatible provider, including supported audio inputs.
- **ChatGPTAgent** — Executes native model turns through a shared ChatGPT subscription connection.
- **CoachAgent** — Adds private career evidence and a local application notebook to a native model agent.
- **HumanAgent** — Suspends a turn until a human supplies the reply through the REPL terminal.
- **NativeFunctionAgent** — Adapts native text/function-call responses into runner decisions; an orchestration component, not a YAML agent type.
- **LlmDecisionAgent** — Uses a decision codec to turn an LLM text response into a runner decision; not a YAML agent type.
- **SystemOneDecisionAgent** — Evaluates typed, closed-schema questions for host policy; a draft decision component, not a YAML agent type.

## EchoAgent

- Implements `Agent[Any]` in `core/shared/src/main/scala/fmgp/yallmo/agents/EchoAgent.scala`.
- Finds the latest `MessagePayload.User`, ignoring assistant messages, instructions and context.
- Returns one assistant message containing `ECHO: ` followed by the exact text, preserving whitespace and Unicode.
- Empty user text is valid; missing user text fails with `InvalidMessage`.
- Needs no provider, model or filesystem; the configured program denies tool calls and has no mutable state.

## FolderStructureAgent

- Implemented in `core/jvm/src/main/scala/fmgp/yallmo/agents/FolderStructureAgent.scala`; requires `filesystem.root`.
- Ignores request content and recursively reviews directory/file names without reading their contents.
- Loads the review count from `state.jsonl`, defaulting to zero only when that file is absent.
- Rewrites `fs-structure.json`, appends the incremented count to `state.jsonl`, and returns the tree as JSON text.
- Excludes both output files from the tree; uses no provider or tools and assumes sequential, exclusive root access.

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
- The shared connection owns OAuth and HTTP inference; the adapter handles turn mapping and diagnostics.
- Returns text, reasoning continuations and function calls; audio input is unsupported and tools run in the runner.

## CoachAgent

- Implemented in `core/jvm/src/main/scala/fmgp/yallmo/agents/CoachAgent.scala`; requires a root and one OAI/ChatGPT provider.
- Binds local application-notebook functions and a native delegate at initialization.
- Reloads approved, size-limited career evidence on each turn and inserts it as untrusted context, not instructions.
- Adds coaching instructions and restricts tools to the local notebook before calling the delegate.
- Returns advice or notebook function calls; evidence is read-only and no external messages/applications are sent.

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
- Converts returned function calls into requested runner actions, or non-blank assistant text into a final answer.
- Preserves reasoning continuations; the runner validates/executes actions and enforces the run budget.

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

- `AgentCatalog` recognizes the first six overview entries as `agentType` values; map keys name agent instances.
- For example, `agents.Echo.agentType: EchoAgent` selects the echo program, not a provider or profile.
- Native adapters currently select protocol integrations; their names do not make a persona/profile a different program.
- `ProviderFreeAgentProgram` adapts Echo/folder text replies into final decisions and denies direct tool invocations.
- `FolderAgentProgram` remains a compatibility entry point to that same shared wrapper.
- `AgentRunner` owns tool execution and limits; orchestration owns conversation persistence.
