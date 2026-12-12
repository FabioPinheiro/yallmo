
## TODO & IDEAS

- [Add metadata to Blob and Preview](docs/future-plan/Blob-metadata-and-media-preview.md)

- [ ] Explore the [Google Modern Web Guidance](https://developer.chrome.com/docs/modern-web-guidance)

### Follow-ups from retired plans

Implemented plan records now live in `lixo/completed/`; moving them does not close these items.

- [x] **Blob append failure:** in `core/jvm/src/main/scala/fmgp/yallmo/orchestration/OrchestratorLive.scala`, append the message successfully before capturing the producer exit/finalizing its buffer. Permanent regression coverage in `StorageAudioSuite` proves failed message persistence never submits an empty blob or consumes its ID on either storage backend; producer failure, cancellation and defects still preserve collected bytes after a successful append.
- [ ] **Managed history acceptance:** manually inspect a synthetic rewritten session in the graph; run the opt-in synthetic-data live System One + conversational-provider smoke only with explicit consent; disposition qualified full-server/REPL failures. Automated validation is not live acceptance.

### TODO - Reasoning order and chat presentation

Reasoning records sometimes appear after the final assistant reply in the web-harness chat. This does not necessarily mean the model continued reasoning after answering: the current harness separates and reconstructs the provider response before persisting it.

**Current implementation:**

- `core/shared/src/main/scala/fmgp/yallmo/orchestration/NativeFunctionAgent.scala` concatenates assistant text from the provider response and collects reasoning records separately into `AgentTurn.additionalMessages`.
- `core/shared/src/main/scala/fmgp/yallmo/orchestration/AgentRunner.scala` constructs `generated` as `assistant ++ additionalMessages`, so accompanying reasoning is persisted after assistant text, including on final-answer turns.
- `web-harness/src/main/scala/fmgp/yallmo/webharness/ChatView.scala` renders transcript order rather than reconstructing the provider's original output order.
- For OpenAI Codex, a reasoning record can include an optional provider-supplied summary and an opaque encrypted continuation. These are not equivalent to readable internal reasoning; continuation data must remain available for provider replay without being exposed or spoken as user-facing text.

**Explore before choosing a fix:**

- [ ] Trace provider output order through mapping, `AgentTurn`, persistence, pending observations and refreshed history. Cover final answers and tool-call turns; establish which ordering information is currently lost.
- [ ] Evaluate preserving ordered provider output instead of splitting and concatenating it. Account for multiple assistant text items, interleaved reasoning/tool calls, replay requirements and compatibility with existing stored sessions. Do not assume swapping the two collections restores the original order.
- [ ] Decide how chat should present reasoning summaries: collapsed by default, grouped with the corresponding reply, or omitted from the normal transcript with details available elsewhere. Keep storage/replay semantics separate from display preferences.
- [ ] Add regression coverage for reasoning before/after assistant text, multiple output items, tool-call turns, and consistent ordering between live updates and history reloads.
- [ ] When implementing the proposed Auto-read toggle near agent selection, select eligible completed assistant replies explicitly—not the last transcript record. Exclude reasoning/continuations and tool traffic, and avoid replaying speech on reload or conversation switches.

### TODO other

- [ ] Authentication, cancellation/status APIs and richer run-management machinery.
  - [x] Browser disconnect diagnostics, bounded automatic reconnect and authenticated status-only `turn.recover`, without authoring replay. Terminal status expires after 15 minutes; unavailable status still requires history review.
  - [x] Retain mounted conversations/drafts on temporary login-check network failure. Page reload/logout persistence remains separate.
- [x] Review test and check all test that extends FunSuite or `Unsafe.unsafe { unsafe ?=> ... }` and use munit-zio lib!
- [ ] TerminalVoiceModeStatus.remoteConnection Remove!
- [x] Rename web harness package to `fmgp.yallmo.webharness`
- [x] Review ServerApplication graceful-shutdown See https://zio.dev/reference/core/zioapp#graceful-shutdown-timeout
- [ ] [Local RAG demo](RAG.md)
- [x] Flatten Scala execution packages under fmgp.yallmo.tool.scalamode
- [ ] Reorganize imports order
- [ ] Orchestrator - FIXME REMOVE all unsupported methods from the trait Orchestrator
- [ ] Review RPC's MessageSnapshot vs Message. Do we realy need MessageSnapshot or can we reuse the other models?
  - Its just becuase of encryptedContent ProviderContinuation? For me that is not a good reason enough I don't care that much! 
- [ ] It would be nice to have a default agent. Like 'fabio' could always defualt to agent 'Ananse' when it connects
- [x] Lets add filters to #/graph. I want one for the user! When selected lets filter the conversation where the user was not involved
- [ ] A agents shoud have the option to not store the messages. Like in the case of Transcriber-SherpaOnnx
- [ ] Just one tasks each time ...? Why do I need to way for a replay?
- [ ] ReadSkill - If we read the skill two two in a context it should log a warning
- [ ] Handel error "OpenAI Codex returned HTTP 429" in mgp.yallmo.provider.openai.ChatGPTAgent.turn - (quota/billing limit)
- [ ] In YallmoProtocol's MessageSnapshot loadedSkills: use Seq type instead of Chunk
- [ ] rename fmgp.yallmo.orchestration.config.ProviderId to fmgp.yallmo.model.ProviderId
- [ ] question InvocationOutput(payload: MessagePayload, inference: Option[InferenceMetadata] = None) be a more geral class for everyone in model?
  - [ ] then in ManagedHistory merge appendAt appendInferenceAt.
- [ ] why is trait StorageStore not in the model module?
- [ ] Remove the in-memory storage
- [ ] UI remove the page #messages (All messages)

### ERROR

#### Astra request timed out! 

- Handle the error better
- Implement the **Regenerate Context Flow Pattern**! (a button and maybe an automatically retry scheduler) 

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

### REPL

- [ ] Agent Comands - Each agent should bring their own comments to the REPL.

### TODO - Newest Inference Engines

Docker Model Runner is no longer sufficient for the experiments I want to run. I want direct access to the latest **vLLM** and **llama.cpp** engines and APIs, without waiting for Docker Model Runner to expose their capabilities.

- **Incremental input and output:** stream text and audio chunks into supported backends and process them while more input is arriving; receive text and audio chunks incrementally. Streaming output alone is not enough. Actual support depends on the engine, model, and endpoint.
- **Realtime voice experiments:** try [Voxtral Mini 4B Realtime](https://huggingface.co/mistralai/Voxtral-Mini-4B-Realtime-2602) through [vLLM's Realtime API](https://docs.vllm.ai/en/latest/serving/online_serving/speech_to_text/#realtime-api) for incremental speech-to-text. Conversation and speech synthesis remain separate capabilities, composed as needed.
- **System One models:** experiment with constrained decision models alongside conversational models, keeping their contracts separate. Run **Laya in a custom Docker container** and integrate it through the [System One / Jev boundary](docs/system_one/System_One_Overview.md), rather than treating it as a chat-completion model.

### IDEA - /btw

Add a command that entres a conversation mode. Where its not allowed to use most of the tool. Specially, is not allowed to modify anything.
It can still have submode to search the files in the FS and search the Internet
When exiting this mode a summary will be written back into the context of the other.

The idea is to have a conversation, discuss ideas and understanding the options.

### IDEA - agents can share tools/functions with other agents

We have use capture-checking to make sure those tools don't space the resquet

### CLEANUP

- [x] Remove `browser-STT-TTS/`, its REPL asset packaging/static routes, and obsolete references/tests. Web-harness audio remains unchanged.
- [ ] Deprecate voice in the REPL, including JVM microphone capture and the retained legacy browser-audio backend.
- [ ] Clean up `TODO.md`.
- Old implemented plans moved to `lixo/completed/`; unfinished proposals remain in `docs/PLANS.md`.