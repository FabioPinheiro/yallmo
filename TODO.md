# TODO & Ideas

Pending work is grouped by area. Completed items are recorded at the end; moving a plan to
`lixo/completed/` does not close its unfinished follow-ups. Active proposals remain in `docs/PLANS.md`.

## New Items

- [ ] UI - We have Author in the graph page but not in the Left site bar
- [ ] UI - Remove remove the top bar in the graph bar (it just says "Conversation graph" there is no need for that) 
- [x] UI - The Raw button is missing. We show all message as processed Markdown. Buy show time I want to see the raw to copy some part of the text.
- [ ] Context - We should Send context about the front end Supported Capabilities:
    - [x] APP Context - Report Markdown and Mermaid rendering support from the web app
    - [ ] APP Context - Front end should have a tool to inspect the logs notifications errors What is the UI showing and what text is selected.

## Maintenance and cleanup

- [ ] Remove `TerminalVoiceModeStatus.remoteConnection`. It currently controls connected/local hints and selected-agent display; preserve those behaviors when refactoring.
- [ ] Reorganize import order.
  - [x] Normalize imports in the `protocol/` module: group project, JDK/Scala and third-party imports; sort named selectors.
- [ ] Remove unsupported methods from the `Orchestrator` trait after reviewing implementations and callers.
- [ ] Deprecate voice in the REPL, including JVM microphone capture and the retained legacy browser-audio backend.
- [ ] REVIEW and cleanup scala-developer:
  - [ ] [Scala Testing](yallmo-storage/skills/scala-developer/references/07-testing.md)
    - MUnit and MUnit + ZIO style.
    - rules to remove/cleanup old tests

## Storage, messages and protocol

- [ ] [Add metadata to blobs and media previews](docs/future-plan/Blob-metadata-and-media-preview.md).
- [ ] Review RPC `MessageSnapshot` versus domain `Message`. Can they share a model while preserving the public/private provider-continuation boundary?
- [ ] Allow agents to opt out of storing invocation messages, for example `Transcriber-SherpaOnnx`.
- [ ] Move `fmgp.yallmo.orchestration.config.ProviderId` to `fmgp.yallmo.model.ProviderId`.
- [ ] Consider making `InvocationOutput(payload: MessagePayload, inference: Option[InferenceMetadata] = None)` a general model type.
  - [ ] Then consider merging `ManagedHistory.appendAt` and `appendInferenceAt`.
- [ ] Review whether `StorageStore` belongs in the model module.
- [ ] Remove in-memory storage.

## Server and execution

- [ ] Finish authentication, cancellation/status APIs and richer run-management machinery. The completed recovery work below does not close this broader item.
- [x] Allow a default agent per user via `users.<name>.defaultAgentId` in `yallmo.yaml`, for example `fabio` selecting `sol` on connection.
- [ ] Review the one-task-at-a-time interaction: why must a user wait for a reply before sending another task?
- [x] Handle OpenAI Codex HTTP 429 quota/billing errors in `fmgp.yallmo.provider.openai.ChatGPTAgent.turn` via the shared Codex connection. Distinguish temporary throttling and unknown 429s.
- [ ] Add a graceful shotdown that informs any oprn WS in /rpc. FE can retry after 1 min?!

## Reasoning order and chat presentation

Reasoning records sometimes appear after the final assistant reply in the web-harness chat. This does not
necessarily mean the model continued reasoning after answering: the harness currently separates and reconstructs
the provider response before persisting it.

Current implementation:

- `core/shared/src/main/scala/fmgp/yallmo/orchestration/NativeFunctionAgent.scala` concatenates assistant text and collects reasoning records separately into `AgentTurn.additionalMessages`.
- `core/shared/src/main/scala/fmgp/yallmo/orchestration/AgentRunner.scala` constructs `generated` as `assistant ++ additionalMessages`, so accompanying reasoning is persisted after assistant text, including on final-answer turns.
- `web-harness/src/main/scala/fmgp/yallmo/webharness/ChatView.scala` renders transcript order rather than reconstructing the provider's original output order.
- OpenAI Codex reasoning may contain an optional provider-supplied summary and an opaque encrypted continuation. These are not equivalent to readable internal reasoning; continuation data must remain available for provider replay without being exposed or spoken as user-facing text.

Explore before choosing a fix:

- [ ] Trace provider output order through mapping, `AgentTurn`, persistence, pending observations and refreshed history. Cover final answers and tool-call turns; establish which ordering information is lost.
- [ ] Evaluate preserving ordered provider output instead of splitting and concatenating it. Account for multiple assistant text items, interleaved reasoning/tool calls, replay requirements and compatibility with stored sessions. Do not assume swapping two collections restores the original order.
- [ ] Decide how chat should present reasoning summaries: collapsed by default, grouped with the corresponding reply, or omitted from the normal transcript with details elsewhere. Keep storage/replay semantics separate from display preferences.
- [ ] Add regression coverage for reasoning before/after assistant text, multiple output items, tool-call turns, and consistent ordering between live updates and history reloads.
- [ ] When implementing the proposed Auto-read toggle near agent selection, select eligible completed assistant replies explicitly—not the last transcript record. Exclude reasoning/continuations and tool traffic; avoid speech replay on reload or conversation switches.

## ERROT

- [ ] the reasoning_content is Specifical model. We cannot go from open AI to DeepSek. If we have reasoning_content. We need tracibility on Reasoning message and cache, It needs to be by provider id + model name!
AgentRunner failed: Agent 'flash' failed: OpenAI-compatible endpoint returned HTTP 400: {"error":{"message":"The `reasoning_content` in the thinking mode must be passed back to the API. (request_id: 72c22090-74d9-4faf-ac89-10c7f0af2070)","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}

## Provider timeout handling

- [x] Report Astra/OpenAI Codex request timeouts to the frontend separately from agent run timeouts, without replaying the turn.
- [x] Implement the [Regenerate Context Flow Pattern](yallmo-storage/skills/yallmo-guide/context-flow-patterns.md#regenerate) in Chat. Retry/Continue uses the current session; Regenerate opens a new one. Both allow another agent. No automatic retries.

Original timeout report (before typed provider failures):

```text
timestamp=2026-12-12T01:03:14.874251304Z level=ERROR thread=#zio-fiber-1982275831 message="AgentRunner failed: Agent 'astra' failed: OpenAI Codex request timed out" location=fmgp.yallmo.orchestration.AgentRunner.runAccepted file=AgentRunner.scala line=170 agentId=astra agentRunnerId=120a1432-a780-4ef2-9207-8a5631efbcad rpcMethod=turn.submit sessionId=97fea63b-130d-4a96-86f9-21c2b8dc87d7 connectionId=9299c7e7-41da-4b09-b70f-549fc9d83903
timestamp=2026-12-12T01:03:14.876054596Z level=ERROR thread=#zio-fiber-1982275831 message="Session execution failed" cause="fmgp.yallmo.model.YallmoError$AgentExecutionFailed: Agent 'astra' failed: OpenAI Codex request timed out
        at fmgp.yallmo.model.YallmoError$AgentExecutionFailed$.apply(YallmoError.scala:78)
        at fmgp.yallmo.orchestration.NativeFunctionAgent.nextWith$$anonfun$1$$anonfun$1(NativeFunctionAgent.scala:97)
        at zio.Cause$Fail.map(Cause.scala:998)
        at zio.ZIO.mapError$$anonfun$1(ZIO.scala:1004)
        at zio.ZIO.mapErrorCause$$anonfun$1(ZIO.scala:1016)
        Suppressed: fmgp.yallmo.model.YallmoError$HttpFailure: OpenAI Codex request timed out
                at fmgp.yallmo.model.YallmoError$HttpFailure$.apply(YallmoError.scala:154)
                at fmgp.yallmo.provider.openai.OpenAiCodexClient.completeAuthenticated$$anonfun$1$$anonfun$5(OpenAiCodexClient.scala:207)
                at zio.ZIO$.fail$$anonfun$1(ZIO.scala:3249)
                at zio.ZIO$.failCause$$anonfun$1(ZIO.scala:3260)
```

## Acceptance and exploration

- [ ] **Managed history acceptance:** manually inspect a synthetic rewritten session in the graph; run the opt-in synthetic-data live System One + conversational-provider smoke only with explicit consent; disposition qualified full-server/REPL failures. Automated validation is not live acceptance.
- [ ] Explore [Google Modern Web Guidance](https://developer.chrome.com/docs/modern-web-guidance).
- [ ] [Local RAG demo](docs/RAG.md).

## REPL

- [ ] Agent commands: each agent should expose its own commands to the REPL.

## New inference engines

Docker Model Runner is no longer sufficient for the experiments I want to run. I want direct access to the latest
**vLLM** and **llama.cpp** engines and APIs, without waiting for Docker Model Runner to expose their capabilities.

- [ ] **Incremental input and output:** stream text and audio chunks into supported backends while more input is arriving; receive text and audio chunks incrementally. Streaming output alone is not enough. Actual support depends on the engine, model and endpoint.
- [ ] **Realtime voice experiments:** try [Voxtral Mini 4B Realtime](https://huggingface.co/mistralai/Voxtral-Mini-4B-Realtime-2602) through [vLLM's Realtime API](https://docs.vllm.ai/en/latest/serving/online_serving/speech_to_text/#realtime-api) for incremental speech-to-text. Conversation and speech synthesis remain separate capabilities, composed as needed.
- [ ] **System One models:** experiment with constrained decision models alongside conversational models, keeping their contracts separate. Run **Laya in a custom Docker container** and integrate it through the [System One / Jev boundary](docs/system_one/System_One_Overview.md), rather than treating it as a chat-completion model.

## Ideas to explore

### `/btw` read-only conversation mode

Add a conversation mode for discussing ideas and understanding options. Most tools—especially modification tools—would
be unavailable. Optional submodes could search the filesystem or Internet. On exit, write a summary back into the
original context.

### Agents sharing tools/functions

Explore agents sharing tools/functions with other agents. Use capture checking to ensure shared tools do not escape
their request scope.

## Completed

- [x] Make native `systemctl --user start` and `restart` of `yallmo-dev.service` fail if build and HTTP readiness exceed one startup deadline.
- [x] **Blob append failure:** append the message successfully in `core/jvm/src/main/scala/fmgp/yallmo/orchestration/OrchestratorLive.scala` before capturing the producer exit/finalizing its buffer. `StorageAudioSuite` covers failed persistence on both storage backends, plus producer failure, cancellation and defects after a successful append.
- [x] Add browser disconnect diagnostics, bounded automatic reconnect and authenticated status-only `turn.recover`, without authoring replay. Terminal status expires after 15 minutes; unavailable status still requires history review.
- [x] Retain mounted conversations/drafts on temporary login-check network failure. Page reload/logout persistence remains separate.
- [x] Review tests extending `FunSuite` or using `Unsafe.unsafe` and adopt munit-zio.
- [x] Rename the web-harness package to `fmgp.yallmo.webharness`.
- [x] Review [ServerApplication graceful shutdown](https://zio.dev/reference/core/zioapp#graceful-shutdown-timeout).
- [x] Flatten Scala execution packages under `fmgp.yallmo.tool.scalamode`.
- [x] Add graph filters by participating user.
- [x] Remove `browser-STT-TTS/`, its REPL asset packaging/static routes, and obsolete references/tests. Web-harness audio remains unchanged.
- [x] Use `Seq` instead of `Chunk` for `YallmoProtocol.MessageSnapshot.loadedSkills`, preserving JSON encoding and legacy decoding.
- [x] Clean up `TODO.md`: group pending items, separate completed work, fix the RAG link and format the retained error log.
- [x] Warn when a successful `readSkill` call reloads an exact skill/section reference already present in the current context. Reads remain permitted; warnings contain references, not contents, and no loaded-state cache is retained.
- [x] Remove the All messages page (`#/messages`), its navigation/shortcut and page-only code. Use the conversation graph to inspect stored messages.
