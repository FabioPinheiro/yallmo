# What information survives, and for how long?

**Agreed:** [ResourceInfo](../resources.md) is an optional entry keyed by `ResourceId`. `lastUpdate` tracks changes to the entry, not changes to the resource. **Open:** which information to keep, how to combine updates and when to expire it.

## Example: one immutable Blob

| Event | Information retained by the service |
| --- | --- |
| Monday: a Blob is stored. | No entry is required. If the service records initial information then, `lastUpdate` is Monday. |
| Wednesday: an agent adds a description. | If retained, the entry now has `lastUpdate` Wednesday, whether or not an entry existed before. |
| Thursday: a tool adds a transcript link. | If retained, `lastUpdate` is Thursday. The audio bytes are unchanged. |
| Friday: a client reads the entry. | If still present, `lastUpdate` remains Thursday. |
| The entry expires. | A lookup can return `None`. The Blob may still be readable by ID. |

## Retention options

| `ResourceService` policy | Benefit | Cost |
| --- | --- | --- |
| Discard additions | No dependency on storage; a valid minimal implementation. | No read-after-write guarantee for descriptions or links. |
| Memory only | Cheap sharing during a run. | Eviction or restart loses contributions. |
| Persistent | Useful for collaborative annotations across restarts. | Requires retention, access and conflict rules. |
| Mixed | Keep authored notes, recompute transient observations. | Callers need to know which additions are durable. |

## Open choices

- **TTL renewal:** expire relative to `lastUpdate` (simple, but frequent edits can keep an entry forever), or retain a fixed deadline unless explicitly changed (predictable, but a recent addition may expire quickly). Should individual observations also have shorter lifetimes? A source's own availability deadline is separate.
- **Fixed and dynamic fields:** typed fields make common information easy to validate; extensible properties let tools add new facts. Which fields are shared across kinds? If a value is computed on demand, distinguish reading it from saving a refreshed value. Only a change to the entry updates `lastUpdate`.
- **Concurrent contributions:** one editable description is simple but writers can overwrite each other. Attributed notes preserve disagreement and observation times at the cost of more history. For a live stream, receiving a byte is not an entry update unless the service records a change.
