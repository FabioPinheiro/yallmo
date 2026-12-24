# Where should message order live?

**Agreed:** a reference names a resource; an attachment requests automatic inclusion. Both carry a `ResourceId`. [Inline mentions](../inline-references.md) stay in the original text and contribute to the same list of mentioned IDs as explicit `Reference` parts. Do not send both representations of one occurrence.

**Open: content parts versus payloads.** The [multimodal draft](../multimodal-messages.md) shows the proposed Scala shape. Test it with one comparison, two calls in a single model response, and one result containing several images.

| Option | Benefit | Cost |
| --- | --- | --- |
| Ordered parts inside `User`, `Assistant` and a tool result | One owner for a phase or call ID; labels stay next to images. | Adds a second level of ordering if events also contain multiple payloads. |
| Only ordered payloads, such as `User(Text(...)), User(Attachment(...))` | Fewer collection types. | Needs explicit grouping to distinguish adjacent assistant segments and avoid inventing multiple results for one call. |

The [ordered payload proposal](../../../../../docs/FIXME-MessageData-Seq-MessagePayload.md) concerns response membership and one usage record for an entire model call. It can coexist with ordered content parts. Today `MessageData` stores one payload; `AgentTurnResponse.output` already preserves multiple items. Never invent historical groups from adjacency.

**Preference for discussion:** one segment or result owns ordered parts. `Reference(id)` and `Attachment(id)` are distinct parts in the proposed shape. One result can mention a report and attach two images while keeping a single call ID. The immutable part records intent, not mutable load status.
