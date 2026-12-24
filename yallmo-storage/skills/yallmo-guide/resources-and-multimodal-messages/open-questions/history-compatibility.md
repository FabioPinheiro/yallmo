# How small can the compatibility layer be?

**Open: wire representation.** [Message.scala](../../../../../model/shared/src/main/scala/fmgp/yallmo/model/Message.scala) verifies `MessageId` by hashing the re-encoded `MessageData`. Accepting old JSON while always writing a new form would break history.

| Option | Benefit | Cost |
| --- | --- | --- |
| Retain legacy wire cases and expose one ordered content view | Smallest change to existing hashes and codecs. | Legacy cases remain in the model. |
| One in-memory shape with a compatibility codec | Fewer cases for callers. | The codec must remember enough to reproduce the original encoding, including the legacy audio tag. |

**Preference for discussion:** retain existing cases first. Project `User(text)` and `Assistant(text, phase)` as one text part while preserving phase. Project legacy `AudioAttachment` as an attachment to the existing Blob, not a reference-only mention. Preserve the legacy format, description and wire representation. Give new content a distinct, unambiguous encoding. Never fall back to legacy decoding for malformed new data. Derive [inline mentions](../inline-references.md) from old and new text without serializing an extra ID list in `MessageData`. No implicit migration, group inference or rehashing.

**Evidence needed:** unchanged JSON, IDs and parent links for old text, phased assistant and audio fixtures; invalid hashes still rejected. New mixed, repeated and media-only content round-trips on JVM and Scala.js. A missing resource, dead socket or unavailable `ResourceService` must not affect decoding.
