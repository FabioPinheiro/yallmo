# Messages Type

## Yallmo messages and OpenAI request mappings

`MessagePayload.role` is a `MessageRole` enum. Its `wireName` preserves the public transcript label; it is not the role to send to every provider. The `MessageRole` companion maps roles to provider placements, while adapters still build provider-specific payloads. **Omitted** means the adapter sends nothing for that payload. **Rejected** means the adapter refuses the request.

| `MessagePayload` | Yallmo `role` | OpenAI Chat Completions | OpenAI Codex Responses |
| --- | --- | --- | --- |
| `Instructions` | `system` | `system` message | Top-level `instructions` for the final item; `developer` message for earlier items |
| `Directive` | `developer` | `developer` message | `developer` message |
| `User` | `user` | `user` message | `user` message with `input_text` |
| `AudioAttachment` | `user` | `user` message with `input_audio` | Rejected: audio input is unsupported |
| `Assistant` | `assistant` | `assistant` message without phase | `assistant` message with `output_text` and optional `phase` |
| `Context` | `context` | `user` message with labeled context | `user` message with labeled context |
| `RagResult` (legacy) | `context` | `user` message with retrieval results | `user` message with retrieval results |
| `Reasoning` | `reasoning` | Omitted | `reasoning` item for a Codex continuation; otherwise omitted |
| `ToolCall` | `tool_call` | Entry in an `assistant` message's `tool_calls` array | `function_call` item |
| `ToolOutput` | `tool_result` | `tool` message linked by `tool_call_id` | `function_call_output` item linked by `call_id` |
| `Workspace` | `workspace` | Omitted | Omitted |

`bloodcode` builds are `ToolOutput` messages, **not** user attachments. A successful browser build references an already-stored Wasm blob; its bounded manifest is visible to the Harness, not the model. The output message ID selects the exact build. Running it is a local viewer action and creates no messages. [Protocol and access](../../../server/PROTOCOL.md#bloodcode-and-webassembly-artifacts).

A successful built-in `edit` persists a runner-owned `FileEdited` tool result: the call ID, requested path, workspace and original start positions in argument order. Lines and UTF-16 columns are one-based, excluding an initial BOM. Providers receive only `Applied 1 edit.` or `Applied N edits.` The original call remains unchanged and is the only stored copy of the replacement text. Live and saved message headers expose only the bounded positions for this result; on demand, the Web Harness pairs them with the exact ancestral tool call to show the requested replacements, not a byte-exact patch. If that call is unavailable, the summary still renders. Historical generic previews and edit errors keep their text.

`TtsAgent` deliberately reuses `AudioAttachment` for generated WAV responses. Its response is authored by the configured narrator and parented to the accepted `User` input; that does not change the payload's global User role or the provider projections above. Web Harness Read is ephemeral `speech.synthesize` and creates no messages or blobs. Legacy `SpeechRequest`/`SpeechClip` payloads are retired; affected stores require [offline migration](../../../server/PROTOCOL.md#legacy-speech-stores) before cutover.

### Bedrock Converse and DeepSeek role mappings

The shared mappings describe placement only; neither provider is enabled by them. In Bedrock Converse, `System` and `Developer` use the request-level `system` field, and `ToolResult` is a `toolResult` block in a `user` message. In DeepSeek, `System` and `Developer` map to `system`, and `ToolResult` maps to `tool`. `Context` may use `latest_reminder` only when applicable to the selected endpoint; it is not a universal wire role. OpenAI Codex Responses continues to use its distinct typed input items as shown above.

## History and request assembly

- Managed `AgentRunner` keeps only the latest rendering `Directive` in the turn's request context. `AgentTurnRequest.modelInput` also applies this rule to requests built from raw history. Stored history and unrelated directives stay intact, and every retained directive stays in its original position. `NativeFunctionAgent` drops historical `Instructions` and appends the active agent's instructions last. The configured system prompt is followed by any `config.guidelines` bullets; final request projection then appends the skill catalog if available. Skills marked `hide-from-catalog: true` are omitted from the list but remain discoverable with `searchSkills` when enabled and permitted. `disable-model-invocation: true` excludes a skill from both. Search guidance can appear without a catalog. Earlier `Instructions` reach the Codex mapper only if another caller includes them in the request.
- `turn.submit` saves a rendering `Directive` immediately before the prompt when it receives a first or changed `clientCapabilities` snapshot. The application builds its text from the supported formats, not client-supplied instructions. Omission retains the snapshot from accepted ancestry; forks and regeneration use their selected history. Rendering guidance does not enable tools.
- `Context` supplies information, not developer instructions. Both adapters prefix the text with `Context [label]:` and send it as user content. Creating `RagResult` is deprecated since 2.0.0. Use `Context(label, text)` for new retrieval results. `NativeFunctionAgent` converts legacy `RagResult` entries to `Context` before mapping.
- `Workspace` records the [workspace selection](workspaces.md) in saved history and retains the persisted `WorkspaceChanged` tag for existing message IDs. Yallmo uses it to route tools, but neither adapter sends it to the model.

## Optional participant names (planned)

For selected conversations, let the model distinguish participants who share a role, such as two users or two assistant agents. Omit `name` by default. When enabled, add a model-visible `name` to supported messages as the provider request is assembled. This can be an alias rather than the internal `agentId`.

Today, `AgentRunner` reduces each `Message` to its `MessagePayload` too early, losing the author when it builds `RunContext`. Preserve the full `Message` until model input assembly so Yallmo can use `MessageData.agentId` to choose a name without changing the stored payload or rewriting history.

## Source files

- `model/shared/src/main/scala/fmgp/yallmo/model/Message.scala`
- `model/shared/src/main/scala/fmgp/yallmo/model/llm/Turn.scala`
- `core/shared/src/main/scala/fmgp/yallmo/orchestration/NativeFunctionAgent.scala`
- `core/jvm/src/main/scala/fmgp/yallmo/provider/oai/OAIChatCompletionsMapper.scala`
- `core/jvm/src/main/scala/fmgp/yallmo/provider/openai/OpenAiCodexTurnMapper.scala`
