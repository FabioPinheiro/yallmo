# Lifetimes

Yallmo has three ownership levels:

| Lifetime | Dependencies and authority |
| --- | --- |
| Application | Immutable configuration, providers, local executors, storage and lazy SSH transport cache (one owner per configured machine). Shutdown closes transports and active channels. |
| Conversation / accepted ancestry | Persisted messages, including hidden `WorkspaceChanged` events. The latest event in chronological accepted ancestry selects the next operation; no mutable session workspace owner exists. Selection survives restart and follows forks, head moves and rebases. |
| Execution / invocation | `RunContext`, execution identity and accepted-history snapshots. Each recorded `FunctionCall.workspace` fixes that invocation's destination and cwd, independently of later selection changes. |

Cofig ??? REVIEW TODO

Startup supplies application dependencies without choosing a conversation workspace or dialing SSH. `AgentRunner.execution(..., bindAccepted)` binds a fresh prompt snapshot and routing policy from accepted `ManagedHistory` on entry, including branches. Each batch resolves current accepted ancestry again; no synthetic event is appended merely for starting a run. Legacy histories use configured local cwd for workspace-aware operations.

Only successful authorized controls return typed changes, atomically appended with their output. Later calls in a batch containing an attempted change are skipped and require a fresh batch. Explicit remote opt-out keeps an agent fixed local; an authorized saved SSH selection whose target disappears fails closed instead of becoming local.

The SSH cache contains resources only, never histories, `SessionId`s, selection references or cwd-indexed entries. Per-invocation immutable cwd prevents concurrent calls from changing each other's destination. Idle expiry releases a socket; a later authorized invocation reconnects lazily. Status and prompt reads never dial. Disconnect changes selection through history; it does not close another invocation's shared machine transport. No local fallback or dispatched-command replay is permitted.

See [Workspaces](workspaces.md) for permissions, explicitly rooted filesystem boundaries and transport limitations.
