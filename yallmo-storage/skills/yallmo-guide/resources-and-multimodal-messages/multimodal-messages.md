# Multimodal messages and Blob references

**Draft for review · `model` module · not implemented.** [Plan and open questions](README.md). See [current message mappings](../messages.md) and the [Blob metadata proposal](../../../../docs/future-plan/Blob-metadata-and-media-preview.md).

## Goal

A user can attach two labelled images or a workspace document and ask about them in the first model call. The same resources can instead be mentioned by ID without loading them. Preserve order, authorship, call IDs and the original references across reloads. No binary data in `MessagePayload`, no compulsory document copies, and no changes to existing message IDs. Design for video without requiring video support now.

## What we agree on

- A [ResourceId](resources.md) is immutable. Whether its content changes depends on the kind. The message records how it is used, not a mutable `loaded` flag.
- `Reference(id)` sends the ID only. In `Text`, [`$Ref(...)`](inline-references.md) expresses the same intent. A message exposes the mentioned IDs without rewriting its text. No automatic read, preview, description or transcript. Tools can operate on that ID later.
- `Attachment(id)` instructs Yallmo to include the content automatically when that message part is selected for model input. No extra inference or tool call by the model. The resource might not be available.
- Neither case embeds the target. Decoding, hashing and displaying history do not require resolving it. `ResourceInfo` and its optional annotations are not the source of the attachment's bytes.

## Ordered content

Consider one user submission, one model response, then one execution result:

```text
User submission    User[Text("Before"), Attachment(A), Text("After"), Attachment(B), Text("Compare.")]
Model response     Reasoning → Assistant[Text("I'll crop B.")] → ToolCall(c1, stdin = B)
Tool execution     ToolOutput(c1, [Text("Cropped"), Attachment(C)])
```

**Working proposal: ordered parts inside a payload.** One `User`, one `Assistant` segment or one tool result owns its content. A label stays next to its image. A tool result has one call ID, and an assistant segment has one phase. Text-only constructors should remain convenient.

```scala
enum ContentPart {
  case Text(text: String)
  case Reference(id: ResourceId)
  case Attachment(id: ResourceId)
}

final case class MessageContent(parts: NonEmptyChunk[ContentPart])
```

For the same workspace file `plan`:

```text
User[Text("Keep this for later."), Reference(plan)]  → text + identifier
User[Text("Review this plan."), Attachment(plan)]    → text + document content, if available
```

The second request reads the file directly. Its identity does not become a `BlobId`. Keep format types specific to the medium when resolving content: an image cannot have `AudioFormat.Wav`. A filename alone is not proof of format. A resource may support tools but have no model-readable representation, for example an unbounded live stream.

See [message structure](open-questions/message-structure.md) for the grouping alternatives. [What each recipient receives](open-questions/recipients.md) is distinct from [what actually reached the model](open-questions/model-input.md). A missing or unreadable [attachment](open-questions/unavailable-attachments.md) is not an ordinary reference.

## Tool calls and results: both can reference resources

A Blob reference can mean **give these bytes to the tool** or **show this media to the model**. Those operations are independent. An image already in history should not be sent to the model again just because Bash reads it.

```text
ToolCall(c1)     command = "magick png:- -resize 50% png:-", stdin = B, stdout = capture PNG
Execution        Blob B → process stdin → process stdout → new Blob C
ToolOutput(c1)   result = success, content = [Attachment(C)]
```

- A tool returning `Reference(C)` instead gives the model the ID for later processing without loading C. Direct Blob references still contribute to `blobIds`. Never resolve arbitrary IDs just to enumerate Blobs. Preserve ordering and repeated parts. Reusing an immutable Blob read is different from consuming a live stream twice.
- OpenAI function calls carry arguments, not a media content array. A tool schema can name a reference; the host must resolve and authorize it for the recorded [workspace](../workspaces.md). An ID alone grants no access. Keep the provider's original arguments and the accepted binding distinguishable.
- [Pipes and sockets](open-questions/pipes-and-sockets.md) are proposed resource kinds, not just implementation details of Bash. A Scalamode tool could accept a pipe or another agent could consume an incoming socket stream. Neither the live handles nor the stream bytes belong in history. This does not enable local or SSH stream sharing today.

## Recorded audio and transcripts

For a [Chat Completions audio response](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create), retain all returned audio fields without storing the bytes twice:

| Returned information | Proposed owner |
| --- | --- |
| `audio.data` | For newly generated audio, decode once into a Blob and reference it by ID. This is original output, not a copy of an existing document. |
| `audio.transcript` | Preserve the exact optional transcript with the recorded provider output, linked to the audio part. It is not part of the resource ID. |
| `audio.id`, `audio.expires_at` | Provider-specific record associated with this output part. Preserve even after expiry; never use as `BlobId`. |
| Independent assistant `content` | Preserve separately, including when absent. Do not invent a second text part from the transcript. |

A caption or legacy `AudioAttachment.description` is not a transcript. A later transcription can be a separate resource linked to the original recording. Optional `ResourceService` annotations are not a durable copy of either. See [audio and transcripts](open-questions/transcripts.md) for alternatives.

## Backward compatibility

Old message JSON must still verify under the original `MessageId`. Keep compatibility local to the model and never resolve resources during decoding or hashing. See [history compatibility](open-questions/history-compatibility.md) for the codec options and test cases.

## What OpenAI actually supports

[Responses API — create a response](https://developers.openai.com/api/reference/resources/responses/methods/create) · [Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)

| Location | Ordered media support |
| --- | --- |
| Responses user `content` | Interleave `input_text`, `input_image`, files and supported audio. [Video references](https://developers.openai.com/api/docs/guides/tools-video-understanding) use `video_read`. |
| Responses `function_call_output.output` | One `call_id`, with a string or an ordered array of text, images, files and supported audio. |
| Responses assistant output | `response.output` is ordered. An assistant message has output text/refusal parts. [Generated images](https://developers.openai.com/api/docs/guides/image-generation) arrive as separate `image_generation_call` items. Preserve item identity and order for replay. |
| Chat Completions | Ordered user parts; tool messages are text-only. Assistant audio is a separate `audio` field, not a position in the text array. |

These are public API contracts, not promises about every model or Yallmo's Codex endpoint. Check input, generation, tool-result and history replay support separately. Never silently drop media or change the author to make a request fit.

### What counts as tokens?

OpenAI counts the model's formatted input, **not** the HTTP JSON character by character, and **not** just visible text. Roles, message boundaries, instructions, tool schemas, model-visible arguments and results contribute. Native image/audio inputs are processed as media, not tokenized as Base64 prose. Local metadata costs nothing unless projected into model input.

[Image cost](https://developers.openai.com/api/docs/guides/images-vision#calculating-costs) depends on model, dimensions and detail. The [audio understanding guide](https://developers.openai.com/api/docs/guides/audio-understanding) gives a model-specific example: one minute occupies about 600 context tokens but is priced as 1,200 input tokens. Do not generalize that multiplier.

To compare one multipart message with five messages, send both projections to [`POST /v1/responses/input_tokens`](https://developers.openai.com/api/docs/guides/token-counting) with the same model, instructions and tools. Use the actual response's `usage` for accounting. Changing a Scala type alone has no token cost.

### Must we send the bytes again?

| Mechanism | What the next request needs |
| --- | --- |
| Stateless replay with inline media | Resend the media still needed in context, even on a prompt-cache hit. |
| Reusable uploaded file | Send the still-valid provider `file_id` where supported, not the bytes. The media still contributes input tokens. |
| [Conversation state](https://developers.openai.com/api/docs/guides/conversation-state) | Where available, reference a conversation or `previous_response_id` and send new items. Prior input still counts; resend applicable top-level instructions. |
| [Prompt caching](https://developers.openai.com/api/docs/guides/prompt-caching) | Reuses computation for an eligible matching prefix. It is not a file store or conversation handle. A cache key alone cannot retrieve missing media. |

For repeated questions keep the recording or images in the stable prefix and vary the question last. Measure `usage.input_tokens_details.cached_tokens` (already included in `input_tokens`) and `cache_write_tokens` when available. Yallmo's [Codex mapper](../../../../core/jvm/src/main/scala/fmgp/yallmo/provider/openai/OpenAiCodexTurnMapper.scala) currently uses `store: false`, projects history explicitly and rejects audio. Do not assume hosted continuation or file upload support there.
