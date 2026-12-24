# What belongs with an audio response?

**Open: transcript ownership and provider metadata.** Preserve all returned fields without copying binary audio into the message. See the [provider example](../multimodal-messages.md#recorded-audio-and-transcripts).

| Option | Benefit | Cost |
| --- | --- | --- |
| Keep a provider-returned transcript in the recorded output linked to the audio part | Preserves the exact association even if multiple clips occur in one reply. | Requires identifying the correct part; a correction needs a new result. |
| Represent every transcript as a separate identified result | Multiple languages, authors and revisions are easy to link. | More records and an explicit link even for one simple reply. |
| Only annotate the source recording | Convenient discovery. | Not sufficient for required history: `ResourceService` can discard every addition. |

**Preference for discussion:** link the original provider transcript to its rendition, outside `Attachment(id)`. Later transcription, translation or correction is a separate result referencing the recording. Optional annotations can aid discovery but cannot be the only copy. A description is not a transcript.

The provider's temporary audio ID and expiry describe one output. Storing them beside that part simplifies correlation but couples the domain to a provider. Storing them in response metadata keeps the media portable but requires an unambiguous link to the part. Either way, expiry must not invalidate the local Blob or change history.
