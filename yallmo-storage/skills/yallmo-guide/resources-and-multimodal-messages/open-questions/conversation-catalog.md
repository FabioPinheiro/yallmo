# Does a mention keep a resource available?

**Open: conversation lifetime.** A reference in a message, membership in a catalog, current read permission and inclusion in a prompt are independent.

| Option | Benefit | Cost |
| --- | --- | --- |
| Message references only | No additional state; follows history. | No durable list of active resources. |
| Implicit catalog from accepted ancestry | Easy discovery. | Casual mentions accumulate; removal and repeated mentions need rules. |
| Explicit pins alongside mentions | Clear user intent and branch-specific selection. | Extra actions and persisted events. |

**Preference for discussion:** start with mentions. If a persistent list is useful, consider explicit pins following [accepted ancestry](../../lifetimes.md). A fork after `Pin(R)` and before `Unpin(R)` keeps R pinned. Unpinning neither deletes R nor erases previously shared content.

A pin should not freeze a file revision, grant a permission, keep a socket alive or inject the catalog into a prompt. An expired target may remain listed as unavailable.
