# Resources and multimodal messages

**Design notes, not an implementation plan.** The two drafts describe the intended behavior. The topic files compare options; none of those choices is approved by being listed here.

## Goal

Two agents can name the same resource without registering it or reading it. A user can open it without invoking a model. A tool can process it without sending its contents to the orchestrator. When a model does need the content, we can identify what it received without changing the original message.

- [Resources](resources.md) — `ResourceId`, content mutability by kind, optional `ResourceInfo` entries, `lastUpdate`, TTL and `ResourceService`.
- [Multimodal messages](multimodal-messages.md) — ordered text and media, tools, legacy message IDs, OpenAI formats, tokens and caching.
- [Inline references](inline-references.md) — write `$Ref(workspace:HERE:/docs/plan.md)` in ordinary text and extract the mentioned IDs without a tool call.

## Reference or attachment?

Both use the same immutable `ResourceId`. A **reference** sends the identifier only. A model can ask a tool to use it later. An **attachment** is part of the message: Yallmo automatically tries to include the resource content when preparing model input, without another model call and without copying the document into a Blob. The attachment survives even if its target becomes unavailable.

## Open questions

When defining audio and document formats for message parts, revisit the [local TTS `AudioClip`](../../../../core/jvm/src/main/scala/fmgp/yallmo/tts/TtsProvider.scala). It represents temporary playback, not a stored message attachment. Which format information, if any, should the two share?

| Topic | Question |
| --- | --- |
| [Inline reference syntax](open-questions/inline-reference-syntax.md) | How should literal examples, parentheses in paths and unknown kinds behave? |
| [Identity and scope](open-questions/identity.md) | How can two agents derive the same ID without collisions or retargeting? |
| [Information and retention](open-questions/resource-info.md) | Which observations survive, how fresh are they, and what expires? |
| [Unavailable attachments](open-questions/unavailable-attachments.md) | Should a missing attachment stop a request or be marked unavailable? |
| [Changing content](open-questions/content-versions.md) | What should happen if the source changes between model requests? |
| [What each recipient receives](open-questions/recipients.md) | How can a sender forward content without reading it? |
| [Model input history](open-questions/model-input.md) | What evidence tells us what was included in a particular request? |
| [Conversation catalog](open-questions/conversation-catalog.md) | Does mentioning something keep it available on this branch? |
| [Pipes and sockets](open-questions/pipes-and-sockets.md) | How can another agent or Scalamode consume a live stream? |
| [Message structure](open-questions/message-structure.md) | Where do ordered text, references and attachments belong? |
| [Audio and transcripts](open-questions/transcripts.md) | What belongs with an audio response versus a later transcription? |
| [History compatibility](open-questions/history-compatibility.md) | How small can the compatibility layer be while retaining original IDs? |
