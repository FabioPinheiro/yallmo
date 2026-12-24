# Inline resource references

**Design proposal, not implemented.** [Plan](README.md) · [ResourceId](resources.md) · [Message parts](multimodal-messages.md)

## Goal

A human or model can mention a resource in ordinary text without calling a tool. Given just that text, Yallmo can recover every valid mention in order. A message exposes the typed IDs without looking up any resources or rewriting the text.

## Example syntax

The [marker choice](open-questions/inline-reference-syntax.md) is open. These examples use `$Ref(<ResourceId>)`, replacing the placeholder with the encoded ID. The angle brackets are not literal. For example, an assistant can reply:

```text
I compared $Ref(workspace:HERE:/docs/plan.md) with $Ref(workspace:SSH:rpi5:/docs/plan.md).
The first version, $Ref(workspace:HERE:/docs/plan.md), is shorter.
```

There are **three mentions and two distinct resources**. Give the model the syntax and the IDs it may refer to. It can copy an ID into its reply without a function call. Generating a valid-looking ID is not evidence that the resource exists or that the model read it.

## Proposed shared model interface

```scala
final case class ResourceMention(id: ResourceId, start: Int, endExclusive: Int)

object ResourceMention {
  def parse(text: String): Chunk[ResourceMention] = ???
}

// On Message
def mentionedResourceIds: Chunk[ResourceId] = ???
```

`parse` returns occurrences in source order, including repeats. Each range covers the entire marker in the original string, using UTF-16 indices compatible with JVM and Scala.js string slicing. A frontend can turn the ranges into clickable labels without changing the message. Opening a resource is a separate authorized operation.

`message.mentionedResourceIds` returns distinct IDs in first-mention order across the message's text and any explicit `Reference(id)` parts. Attachments are a different use: `Attachment(id)` alone does not count as a mention. If an ID is both mentioned and attached, preserve both intentions. Never append a second reference to the prompt for a marker already present in text.

Use the original text as the source of truth. Derive the list on demand or cache it outside hashed `MessageData`. Do not trust a second client-supplied list, replace a marker with a label in storage, or change historical JSON. Parse actual text parts, not a debug rendering such as `contentStr` or an entire serialized message.

## No implicit effects

`$Ref(...)` is the text spelling of a **reference**, never an attachment. Pass the marker through as text. Parsing does not resolve metadata, check availability, fetch a file, consume a stream, invoke a tool, grant access or pin the ID. In particular a mentioned Blob must not enter a list that triggers mandatory Blob reads. The model can later request an authorized tool operation using the ID.

## Checks for the eventual parser

- The example yields three exact ranges and two typed IDs. Adjacent markers and punctuation after `)` work. Text without markers yields an empty result.
- Preserve internal colons such as `msg:sha256:…` and `debug:LLM:Request:…`. Validate the complete inner value with the same `ResourceId` codec used elsewhere, not a second ID grammar.
- A bare ID, an incomplete marker or an invalid known ID remains text. A broken marker must not hide a later valid one. An offline but syntactically valid reference still counts.
- A marker split across streamed text deltas is recognized in the assembled text. Never join separate message parts to invent a mention. Verify offsets with emoji before a marker.
- Reading old user and assistant messages yields the derived IDs without changing their JSON or `MessageId`.

See [syntax edge cases](open-questions/inline-reference-syntax.md) for literal examples, delimiters and scope.
