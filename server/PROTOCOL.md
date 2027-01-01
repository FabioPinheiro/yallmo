# Yallmo wire protocol

**Implemented: authenticated HTTP sessions and configured execution for browser and JVM clients.**
Log in using `POST /auth/login` before opening `/rpc`; the session cookie and same-origin Origin are validated before upgrade.
See [web authentication](README-SERVER.md#web-authentication) for endpoints, CSRF/proxy requirements and deployment limits.
The listener binds to `0.0.0.0`; expose it remotely only behind an HTTPS-enforcing trusted reverse proxy.

DTOs live in [`YallmoProtocol.scala`](../protocol/shared/src/main/scala/fmgp/yallmo/server/protocol/YallmoProtocol.scala)
and envelopes in [`JsonRpc.scala`](../protocol/shared/src/main/scala/fmgp/yallmo/server/jsonrpc/JsonRpc.scala).
The browser shares protocol/model sources and uses the same initialization and methods as the REPL. HTTP serves static assets and the WebSocket
upgrade only; no conversation/blob REST endpoint or dedicated voice/tool-control API is enabled.
Provider administration and browser OAuth use JSON-RPC on the same WebSocket. Generic binary uploads use JSON-RPC only. Operator-only
`diagnostics.request` reads existing provider-request captures without executing a turn.

## Development restart

`server.restart` is an optional administrator-only request. The standalone host automatically detects restart support
only on Linux inside the exact `yallmo-dev.service` systemd user-unit cgroup (validated through `/proc/self/cgroup`).
Manual, non-systemd, non-Linux and unreadable-cgroup runs start normally without this capability; embedded hosts must
supply support explicitly. No launch flag enables restart, and detection never starts the app or changes unit lifecycle.
The method is advertised in `initialize.methods` only when support is available **and** the authenticated principal's
effective configured user has `admin: true`. The same check is enforced on every request. Default/unknown users,
initialize `userId`, client flags and trusted in-process claimed identities never confer administrator authority.
`initialize.identity.admin` reports this backend-derived status (default `false`); admin alone does not imply host support.
To grant access, add `admin: true` to the intended existing `users.<name>` entry in the private config and restart normally.
Viewer/Operator meanings and other method discovery are unchanged; this is not a general permissions framework.

Parameters must be exactly `{}`: no command, service name, path or arguments are accepted. The fixed implementation
submits `/usr/bin/systemctl --user restart --no-block yallmo-dev.service`, with no shell or sudo. The user service
builds the frontend and waits for the backend to serve HTTP under a single 5-minute startup deadline.
See [the dev unit](../docker/yallmo-sandbox/kit-yallmo/service/yallmo_service/assets/user/yallmo-dev.service).
A result of `{"accepted":true}` acknowledges systemd submission only, not a completed rebuild or a healthy server.
A lost reply or InternalError leaves the outcome uncertain; clients must never automatically replay this mutation.
Submission is bounded to five seconds and its outcome (including failure) is cached for the process lifetime, so
concurrent connections and repeated requests cannot execute another command in the same process.

The web harness confirms interruption of active work, pauses ordinary socket recovery, and checks only
`GET /auth/session` every three seconds, with a five-second fetch timeout and a twenty-minute overall limit.
The old server's 200 response is not completion. When a reachable server responds 401 (restart discards in-memory
sessions), the page reloads for sign-in and new frontend assets. Failed builds leave the host offline: the journal
and manual systemd control remain the recovery path. No new HTTP restart endpoint or offline log endpoint exists.

## Connection and capabilities

Send `initialize` first after the authenticated upgrade. It advertises capabilities; HTTP login already bound the principal.
An omitted `userId` uses the session user; a different claimed ID is Forbidden, including on first initialize.
Client and server share one current contract. There is no application protocol version field, version negotiation or
backward-compatibility layer. JSON-RPC envelopes still require `"jsonrpc": "2.0"`. The inventory/delta contract is a
coordinated replacement: omitted subscription scope now means inventory, subscriptions coexist rather than replace
one another, and turn/rename replies return metadata instead of transcripts. Rebuild and deploy server and clients together.
`OrchestratorWSClient.connect` initializes once before returning; `capabilities` reads that cached result without another request.

Viewer methods: `initialize`, `sessions.list`, `sessions.page`, `sessions.state`, `sessions.get`, `messages.list`, `messages.page`, `messages.ancestors`, `agents.list`, `tools.list`, `skills.list`, `skills.read`, `agents.skills`, `skills.availability`, `blobs.list`, `blobs.read`, `events.subscribe`, `events.subscriptions`, `events.unsubscribe`.
Operator additionally advertises `turn.submit`, `turn.generate`, the read-only `turn.recover`, `sessions.rename`, `sessions.moveHead`, `sessions.create`, `branches.submit`, `agents.invoke`, the ephemeral `speech.synthesize`, `blobs.upload` and the read-only `diagnostics.request`, plus `providers.list`, `providers.login.start`, `providers.login.complete` and
`providers.login.cancel`. The implemented notification is `events.update` (only after subscribing).
The server requires a configured backend; standalone startup requires `--config`. There is no viewer-only server mode.

All configured web accounts are Operators. No anonymous network Viewer or arbitrary claimed-ID login is available.
`clientName` is never authority. Trusted direct in-process RPC callers may still initialize as Viewer or Operator;
that internal contract is not exposed by the WebSocket host.

Initialize result `configuredAgentIds`, when present, is the safe executable-assistant selection catalog. `agents.list`
also contains human/presence IDs and is **not** an executable catalog. Provider/model configuration is not exposed by this catalog; explicit operator diagnostics may show the request model.
Optional `defaultAgentId` is the connected user's configured initial recipient preference, drawn from this catalog and
excluding streaming transcribers. It is omitted for users without a default and anonymous viewers. It neither executes
an agent nor changes owned actors/capabilities. The web harness applies it on first connection and for fresh conversation
composers while preserving selections on reconnect; the connected REPL uses it unless `--agent` was supplied.
The server independently resolves configured assistants; it never accepts executable code or provider state from a
turn request. Initialization binds a `UserId`, not a message author. `Identity = {id: UserId, role: Role,
agentIds: [AgentId], admin: Boolean = false}` advertises server-owned actors, separate from `configuredAgentIds` recipients. The trusted-local
policy provisions `user-<UserId>` for chat and `web-user-<UserId>` for website/harness operations. Ownership mappings
last for the handler's process lifetime and are reconstructed deterministically after restart; there is no ownership
management API. Trusted in-process anonymous viewers have no owned actors.

Every authoring request (`turn.submit`, `turn.generate`, `branches.submit`, `agents.invoke`) requires `actingAgentId`. The server
checks it against the connected user's ownership before mutation/execution; `agents.invoke` additionally requires
`input.data.agentId == actingAgentId`. Missing actors are InvalidParams; unowned actors or mismatched authors are
Forbidden. Recipient `agentId` remains separate and all configured capability checks still apply. Chat and website
actors share one connection; switching actors needs neither reinitialization nor a new session. Read-only and
connection-owned administrative/blob requests do not author messages and remain user/connection-scoped.
User rebinding is rejected. Owned actors colliding with executable runtime IDs are rejected; registered human
actors can reconnect. There is no implicit-author fallback.

Presence is connection-owned and cleaned on disconnect; duplicate same-name viewers retain presence while connected.
A human registered on submit/invoke remains in the runtime registry for the process lifetime, independently of active
viewers. Neither retention nor a stable label is authentication or durable identity.

## Conversation titles

`sessions.rename` is an Operator-only, title-only mutation. It never changes the session ID, executes an agent,
appends a message, or resets provider continuation. It preserves goals, descriptive status, parent lineage and archive state.

```json
{"jsonrpc":"2.0","id":"rename-1","method":"sessions.rename","params":{"sessionId":"conversation-1","expectedRevision":0,"title":"Investigate authentication"}}
```

- `expectedRevision` is the nonnegative durable `SessionMetadata.revision` (0 for absent legacy metadata), not an event revision.
- `title` must be present. A string is trimmed and must contain 1–256 UTF-16 code units on one line, without control characters or Unicode line/paragraph separators.
- Explicit `"title": null` resets the title; presentation then falls back to the session ID. Omission/blank strings are InvalidParams, not implicit resets.
- Result is metadata-only `SessionState`; updates are also visible through the inventory and session event feeds.
- Stale metadata revision returns Conflict. The server does not retry/reapply the edit against a new revision.
- All Operators use the existing trusted-host session policy; this adds no per-session ownership/ACL claim.
- A lost reply is uncertain. Read `sessions.state` before an explicit retry; clients never automatically replay the rename.

General whole-info replacement and archive controls remain in-process Orchestrator APIs, not additional RPC methods.

## Session head updates

`sessions.moveHead` is Operator-only and moves an existing session to an already stored message’s complete ancestry.
Named parameters are `{sessionId, expectedHead, head, confirmRecovery?}`. `expectedHead` must be explicitly present: a message ID for a
nonempty session, or `null` for an empty session. `head` is the target message ID, never a partial transcript.

- Storage atomically compares the current head and validates the target ancestry before replacing the pointer.
- A stale head returns Conflict. Missing, invalid or cyclic target ancestry returns Rejected; the session is unchanged.
- The operation never executes an agent or rewrites messages. Participants, metadata, titles, other sessions and original
  branches are retained. The metadata revision is independent of head changes.
- Result is `SessionState`; existing event feeds also publish the changed pointer.
- There is no automatic retry. On a conflict or lost response, read `sessions.state`, retain the target draft, and ask
  the user to review before another explicit update. It uses the same trusted-Operator policy as other session edits.

### Historical tool recovery

`sessions.get` and `sessions.state` inspect the exact persisted path, including on reload. `toolRecovery` is optional,
not durable metadata. A complete exchange path omits it; older replies and uncertain terminal outcomes may omit it
as well. Its `kind` distinguishes:

- `active`: incomplete path while the application owns the session. Wait and refresh; no recovery target.
- `invalid`: ambiguous or inconsistent tool history. No target.
- `noPoint`: missing results, but no complete prefix that can be continued. No target.
- `rewind`: unambiguous gap with a resumable prefix. `targetHead` is the actual pointer; `visibleMessage` identifies
  the earlier prompt or tool result and may precede hidden workspace records. `excludedCount` counts all later records.

All variants identify `observedHead`. `noPoint` and `rewind` include `missing: [{messageId, callId, name}]` in
transcript order, without arguments or results. A deferred `sessions.get` retains the observation. `EventSession`
is not an ownership signal: refresh `sessions.state` for the selected head and discard mismatched observations.
Resolve uncertain submissions separately before offering recovery.

Only after the operator reviews and confirms a `rewind`, send `sessions.moveHead` once with `confirmRecovery: true`,
`expectedHead: observedHead`, and `head: targetHead`. Under the same admission gate as submit/generate the server
reloads the session and recomputes the permitted target, then uses storage CAS. Busy, Conflict or Rejected never
retarget the request. An ordinary edit cannot bypass confirmation on broken history; a confirmed recovery cannot
act as a general edit on healthy history. A lost acknowledgement requires a fresh read, never automatic replay.
The server changes only the pointer and pauses: no historical outputs, tool calls, inference or prompt resubmission.
External effects are not undone. A later Continue is a separate explicit request.

## Create a session at a message

`sessions.create` is Operator-only. Parameters are `{name: SessionId, head: MessageId}`. The client captures a fresh,
explicit session ID before sending so a lost response can be investigated with `sessions.state` using that same ID.

- The head must already exist. Creation does not run inference, copy messages, or move any existing session.
- The new session points to the selected message's complete ancestry; its initial participant is the authenticated
  creator's website actor. Normal Chat submission adds its author and contributing agents as needed.
- Existing names return Conflict without changing their sessions; an unknown message returns NotFound before creation.
- The result is `SessionState`. Existing event feeds publish the new session.
- Creating the empty session and assigning its head are separate storage operations. A storage failure can leave an
  empty session at the captured name. On an uncertain failure or lost response, inspect that name before any new
  explicit creation; never automatically replay the mutation.

## Framing and bounds

WebSocket `/rpc` carries one complete UTF-8 JSON-RPC document per text message, with no Content-Length header.
Unix framing is not implemented. Requests use named params, including `{}` for no params:

```json
{"jsonrpc":"2.0","id":"r1","method":"sessions.list","params":{}}
```

Responses use exactly one of `result` or `error`. Notifications have no ID and receive no response. Explicit null IDs
are not notifications. Generated IDs are strings; envelope codecs also represent numeric/null IDs. Property order
is irrelevant. Optional application fields are omitted when absent; null decodes as absent. Required null envelope
results/IDs are retained. The handler validates envelopes/params beyond what derived codecs alone enforce.

- 1 MiB assembled incoming/outgoing JSON. Large selected-session baselines/history use the bounded immutable paging protocol below; other oversized responses close with **1009**.
- At most **64** batch members. Batches process sequentially within one admitted connection worker and return one
  aggregate response; other admitted messages can proceed. Empty batches are invalid; notification-only batches send nothing.
- **8** nonwaiting connection workers. Saturation closes with **1013**; no unbounded task/semaphore waiter queue.
  Outgoing text/control sends are serialized. Reads on the same socket remain responsive during a blocked turn.
- JVM client: at most **128** pending requests; correlation by ID, late replies ignored after interruption/deadline.
  Read deadlines default to **15 seconds**; `turn.submit`, `turn.generate`, `branches.submit` and `providers.login.complete` deliberately have **no read deadline**.
- Both transports fail pending waits on close/error. The JVM client requires explicit reconnect; the browser retries
  transient connection initialization up to five times (jittered 1/2/4/8/16-second backoff) and restores eligible read feeds.
  Neither replays authoring requests. A deadline/disconnect is a lost local wait, not evidence that server work stopped.
- JVM transport uses public JDK WebSocket, which sends no Origin by default. It retains strict Unicode/UTF-8 byte
  bounds across fragments, one-message callback backpressure and scoped bounded executor resources. Server-side
  pinned ZIO HTTP framing restrictions remain documented in [README](README.md#security-and-transport-limits).

## Orchestration event subscriptions

Initialized Viewers and Operators may subscribe using the same trusted-host policy as inventory reads. This grants
no authoring rights. A connection owns up to **8** independent subscriptions with unique nonces. Subscribing does not
replace another subscription. Unsubscribing an obsolete/unknown ID is harmless and closes only the matching subscription,
not the shared socket. Failed bootstrap releases only its own slot; disconnect releases every slot. Unsubscribed clients
receive no event notifications. The JVM client exposes `subscribeEvents`, `listEventSubscriptions`,
`nextEventUpdate(subscriptionId)` and `unsubscribeEvents(subscriptionId)`; its argumentless `nextEventUpdate` is valid only when exactly one feed is active.
It never reconnects or replays authoring requests. DEBUG lifecycle logs (`Event subscription registered` / `stopped`)
include connection ID, subscription ID, nonce and the active count; registration includes scope. They do not log message
bodies. Visible Chat normally owns one inventory and one selected-session feed; Graph owns one global feed instead.
See [the event/update audit](../docs/EVENT_UPDATE_AUDIT.md) for measured producer amplification versus subscription leaks.

`events.subscribe` accepts `{nonce, scope?, activity?}`. Omitted scope is metadata-only `{"kind":"inventory"}`.
`{"kind":"all"}` explicitly selects the graph/global inventory; `{"kind":"session","sessionId":"known-id"}`
selects one session; `{"kind":"messages"}` selects live message headers only; `{"kind":"graph"}` selects live message
headers and session updates. Scope products are strict: unknown fields/kinds, invalid IDs, an ID on
`all`/`inventory`/`messages`/`graph`, or a missing ID on `session` are InvalidParams.
This is selection under the existing trusted-host read authorization, not a new security/ownership boundary.

The `messages` scope does not scan storage or activity for a baseline: `messages`, `sessions`, and `pending` are
empty and there is no `next` page. It delivers confirmed public message headers (including detached messages),
without session records or pending events, and forwards `uncertain` for reconciliation via `messages.page`.
`activity: true` and use of this scope on `sessions.activity` are InvalidParams.

The `graph` scope has the same empty, scan-free baseline and activity restrictions. It forwards `uncertain` and
confirmed updates with both public message headers (including detached messages) and session records. Pointer and
metadata updates are delivered even with no new messages; the stream does not backfill ancestry or deliver pending events.

`events.subscriptions` accepts `{}` (or omitted params) and returns an array of
`{subscriptionId, streamId, nonce, scope, startSequence}` descriptors, sorted by `subscriptionId`.
It requires initialization and lists only subscriptions registered on the calling WebSocket, including a
registration whose bootstrap is still in progress. Failed bootstrap and unsubscribe remove that registration;
disconnect removes all registrations. No subscriptions from other sockets are exposed, even for the same user.
The query does not subscribe, unsubscribe, read history, consume events, or reset sequence numbers.
`startSequence` is the original subscription baseline, not the current delivery cursor or a replay position.
With no active registrations it returns `[]`; descriptors contain no messages, session snapshots, or pending payloads.

`EventsSubscribe.Result` contains `{subscriptionId, streamId, nonce, startSequence, messages, sessions, pending, scope, next?, activity?}`;
`scope` echoes the accepted selection:

- Inventory scope returns session metadata only: `messages` and `pending` are always empty; large metadata inventories still use `next` pages.
  It sends confirmed metadata updates (plus uncertainty invalidation and explicitly opted-in activity), never pending transcript observations.
  Chat subscribes to inventory and the selected session independently; the sidebar never needs a global graph baseline.
- `messages`: canonical public `MessageSnapshot` **headers**, with content omitted and no opaque provider continuations.
- `sessions`: `EventSession = {id, agentIds, messageCount, head?, revision, error?, meta?, info?}`. After a successful inventory
  listing, an individual subsequent history-read failure retains summary fields and a sanitized `error`; its absent
  head is **unknown**, not a confirmed empty pointer. Inventory-listing failures still fail bootstrap: filesystem
  listing itself traverses histories, so a missing referenced message can prevent that initial listing.
- `pending`: `[{operationId, messages: [MessageSnapshot], origin?}]` for retained in-flight observations at registration.
- Across session-scope pages, `messages` is **only the complete canonical head ancestry**, ordered parent before child, and
  `sessions` contains only that session's revisioned metadata. Shared/forked ancestry is included even when originally
  observed elsewhere. No standalone branches are included merely because they descend from one of these objects.
- A not-yet-created session is a valid read-only waiting subscription: `messages`, `sessions`, and `pending` may all be
  empty. Subscribe does not create storage state or imply turn acceptance. Other read failures (including corrupt or
  missing stored ancestors) fail bootstrap with sanitized errors and tear down the subscription, rather than inventing
  an empty canonical head. Unrelated corrupt sessions do not participate in a session-scoped read.

### Session execution activity

The read-only `sessions.activity` method accepts `{scope?: SubscriptionScope}` (default inventory) and returns
`{streamId, activity: {revision, running: [SessionId]}}`. Its presence in `initialize.methods` advertises support.
It has the same initialized Viewer read authorization and scope filtering as event subscriptions; it does not expose
request IDs, recovery tokens, identities or execution details. This snapshot alone is advisory, not a reservation.

For live observation, send `events.subscribe` with `activity: true`. The captured, paginated baseline includes
`activity: {revision, running}` even if the set is empty. A missing ID is idle **at that activity revision**. Activity
can include reserved IDs not yet present in storage, including regeneration's destination. Each activity fragment
in a baseline page has the same revision; concatenate `running` across pages before declaring readiness.
Opted-in feeds additionally receive `change: {kind: "activity", sessionIds: [...], running: Boolean, revision}`.
A session scope receives only its own ID; inventory/all scopes receive the affected IDs. Activity has no origin.
Legacy subscriptions omit `activity` and receive neither this baseline field nor activity changes; existing wire
shapes and event kinds remain unchanged unless the client explicitly opts in.

Admission and activity publication use one serialized in-memory authority. Submit, Continue/Regenerate (both source
and destination), and conflicting session-head moves acquire the same gate. Release is finalized on success,
failure or interruption, not inferred from a message, tool result or unchanged head. Work survives caller disconnect;
application shutdown finalizes it. No execution lock is persisted, and a new process has a new stream identity.

Register before reading the baseline, buffer early notifications, and track activity revision independently of
`EventSession.revision` and subscription delivery sequence. Ignore buffered activity at or below the activity
baseline revision, then apply newer start/release updates. A storage snapshot may be newer or older than an activity
observation; never let a pointer revision overwrite activity. Gaps, failed subscriptions, disconnect and changed
stream identity require a fresh authoritative baseline rather than assuming idle or retaining a stale lock.
The server's Busy admission remains the race/correctness authority; an idle observation is never permission to bypass it.

Notifications have exactly the JSON-RPC notification envelope, with no request ID/result/error:

```json
{"jsonrpc":"2.0","method":"events.update","params":{"subscriptionId":"s","streamId":"process-stream","nonce":"client-nonce","sequence":1,"change":{"kind":"pending","operationId":"op","messages":[]}}}
```

`change.kind` is `pending` (`operationId`, public `messages`), `confirmed` (`operationId`, public `messages`, canonical
`sessions`), `uncertain` (`operationId`), or opted-in `activity` (above). Notification params additionally carry optional
`origin: {sessionId, turnId?}`. The same origin appears on bootstrap pending observations. It describes the execution
that produced the observation, **not ownership of Message or proof of canonical membership**. Session submissions
allocate a server-generated opaque turn ID before the prompt write; the prompt and inherited managed-writer fibers
retain it. Ordinary session mutations carry session-only origin. Independent branch submissions/invocations clear
inherited origin, including when called from inside another turn; concurrent contexts do not share provenance.

Pending is an optimistic observation of pending persistence/publication, **not persistence or successful CAS**. Maintain it
separately from confirmed inventory; confirmation promotes it to stored-object inventory, **not automatically to the
canonical transcript**. Session confirmations supply message deltas alongside the revisioned head. Normal appends
include only the appended objects; participant/title/archive changes and unchanged/ancestor-only heads include no
historical message bodies. Forks/rebases include the newly required ancestry relative to the prior canonical chain.
The storage decoration computes this difference once per mutation, not per subscriber, and retains no subscriber-lifetime
seen-message cache. Walk `parentId` from the head over the baseline plus received immutable objects; never use origin,
timestamps, or arrival order to decide membership. Pointer-only CAS, forks, rebases and A → B → A need no aggregate
inventory polling, even when a new head introduces previously unseen ancestors. A stored side-branch
confirmation can have `sessions: []`; a failed CAS may report the competing canonical ancestry instead. Reconcile the
explicit pending overlay separately rather than rendering a stale generated branch as canonical. Uncertainty invalidates
the feed and requires a new subscription/baseline. Never infer rollback, delete stored branches, or replay authoring operations. Failed storage
acknowledgements preserve the original operation error; bounded read-only recovery may still confirm exactly observed
stored messages/canonical session state. Cancellation emits uncertainty without waiting for recovery reads.

Storage and live enqueue run in parallel through one storage decoration covering immutable puts, batches, session
creation/forks, participants and CAS. Pending enqueue completes before its terminal event, even if storage finishes
first. Session intents never publish pointers. A short ordered session-mutation boundary assigns monotonically increasing
process-local revisions to canonical outcomes, including A → B → A and recovered acknowledgements. Immutable object
writers remain independent and preserve their existing parent-before-child/drain behavior. Already-enrolled participant
calls retain backend results/errors but publish no observations; genuine enrollment still publishes normally. The managed
writer does not republish its final checkpoint when that exact snapshot was already acknowledged by a successful CAS.
Recovery reads alone do not count as acknowledgement: failed/unacknowledged publication keeps its finalization retry,
and immutable object persistence is still drained before any publication is skipped. Ordinary queued publications and
direct CAS operations are not deduplicated, including real A → B → A transitions and stale-head conflicts.

The subscriber registers **before** baseline reads. Notifications may precede the subscribe response: register a local
nonce handler before sending, buffer them, and apply matching events from `startSequence + 1` in order after the baseline.
Snapshot session revisions dominate earlier buffered pointer events; do not discard all buffered events through an end
watermark. Independent immutable writes may still be absent from the snapshot: retained pending observations plus their
buffered terminal events cover that race. Deduplicate immutable message IDs; ignore stale subscription generations and
mutable revisions. Notification `sequence` is contiguous **per subscription**, starting at `startSequence + 1`;
filtered-out unrelated observations consume no sequence numbers. `EventSession.revision` is a separate process-local
canonical revision, shared across subscriptions, and may exceed or differ from notification sequence in session scope.
Never compare these two counters. Sequence gaps, overflow, uncertainty, or a new stream identity require a fresh
baseline, not replay.

Per-master bounds: **128** subscriptions; retained pending observations **128 events / 2 MiB**. If pending retention
capacity is exceeded, new history subscriptions fail Busy until untracked in-flight writes settle; `inventory` and
`messages` do not retain pending observations and may still register. Storage is never dropped or rejected
by this policy. Per-subscription buffers allow **128 events / 2 MiB**, conservatively counting all public message
fields (including origin metadata, scoped ancestry, tool names and JSON escaping), with explicit overflow failure
rather than sliding/dropping loss.
An over-limit individual observation or ancestry delta still invalidates the socket for explicit recovery; storage
completes. This is distinct from a long existing history, which is not retransmitted on each update. Large session
baselines use bounded pages (below). All baseline scopes page headers/metadata without exceeding the 1 MiB frame bound.
Connection-scoped subscription producers share a bounded notification queue and one serialized transport sender,
independently of the 8 request workers. Overflow,
oversized notifications (also subject to the **1 MiB** frame limit), or a **5-second** send deadline close only that socket
with **1013** and a sanitized reconnect/resubscribe reason. Unsubscribe, failed bootstrap, disconnect and socket scope
shutdown release registry entries and sender waiters. These bounds measure server egress, not browser rendering speed.
The first buffer overflow per subscription logs a payload-free warning with `cause=event_too_large`,
`cause=queued_bytes_limit`, or `cause=queued_events_limit`, plus subscription/stream IDs, scope/session ID,
local sequence, event type, message/session counts, conservative incoming/queued byte estimates and configured limits.
Queue depth is sampled and may already have decreased as the sender drains it. Byte estimates include the JSON-escaping
allowance; they are not actual encoded frame sizes. A single oversized scoped canonical update can therefore overflow
even with an empty queue and a fast client. The WebSocket close warning includes `connectionId` and `subscriptionId`
for correlation. Wire close reasons remain sanitized; diagnostics never include message contents or tool payloads.

### Header pages and explicit content reads

This is an intentional shared-contract migration, not transparent compatibility: `MessageSnapshot.content` and
`EventMessage.content` are now optional. **Omitted/None means not delivered; Some("") means a loaded empty body;
Some(text) always means the complete public body.** Chunks are never partial `MessageSnapshot.content` values.
That content-projection migration did not change `MessageData`, content addresses or hashes. Native-response accounting
now adds optional outer `Message.inference` and snapshot `inference` fields, described below; old envelopes remain readable.
Public header projection happens before event queues retain or account for observations, without generating a body
string merely to discard it. Snapshot-bearing session/history/list and branch execution replies also contain headers.

Every `events.subscribe` scope uses connection-owned, fixed-membership continuation pages. Each ordinary page contains
at most **128** message/session/pending/activity-ID entries and targets **256 KiB encoded JSON**. The first page is returned inline;
`next` identifies an immutable serialized `EventsSubscribe.Result` page with the same subscription, stream, nonce,
start sequence and scope. No mutable timestamp offsets are used. Appends (including backdated/disconnected objects)
cannot shift captured membership between pages. Pending operations may span pages: merge their messages by operation
and origin without promoting them to persisted objects. Large individual session/pending metadata is not truncated:
an empty inline page refers to a completely chunked page. Graph can render each accumulated header page immediately;
During refresh previews, Graph retains previously published sessions/heads; successful baseline completion alone
replaces the session inventory authoritatively. Pending fragments are consolidated per operation/origin within each
page and across pages. An already-open pending inspector becomes loadable on confirmation without fetching pending
objects. Chat waits for complete canonical ancestry before declaring send/review readiness. Neither needs startup body reads.
`historyDeferred` (false) and `historyHeads` (empty) remain unused legacy fields, not a continuation mechanism.

`events.read {token, offset?: 0}` returns `{offset, text, total, eof}`. Offsets and totals count **UTF-16 code units**,
not UTF-8 bytes; chunks contain at most **32768 code units** and never split a surrogate pair. Clients verify exact
offsets, a consistent total, progress and EOF, concatenate all text, then decode the JSON value once. A token is
connection-owned, sequential/single-consumer and consumed on EOF. It does not execute anything. `events.update`
changes above 256 KiB use `{kind:"referenced", token}`; assemble the full `EventChange` before applying that sequence.
Do not publish partial confirmations, heads or pending batches. Other notifications remain ordered behind that read.
Nested references, gaps, cancellation and old connection generations are rejected/retired, not replayed.
The JVM client invalidates its connection if a dequeued event cannot be fully delivered, including remote errors,
timeouts or interruption while resolving its reference. Cancelling an idle queue wait leaves the connection usable.
Deferred browser terminal callbacks must still belong to their originating connection before reading or publishing.

Event continuations retain at most **4096 entries / 32 MiB escaped encoded text** per connection. They expire after
**5 minutes**, are swept every minute and checked at read time, and are released on EOF, unsubscribe, failed bootstrap
or disconnect. Late producers cannot reinsert pages for a removed subscription. Capacity exhaustion explicitly
invalidates/rejects the feed rather than truncating inventory. Existing per-master pending and subscriber queue limits
still apply to headers/metadata; those bounds can reject unusually large metadata batches without rejecting storage.

`messages.read {id, offset?: 0}` returns `{header, offset, text, total, eof}` using the same surrogate-safe code-unit
chunk bounds. This is a **direct immutable ID lookup**, not an inventory/ancestry scan. The header has content omitted
and exact public metadata, including tool name and execution environment. Every chunk's header and total must agree;
clients enrich a snapshot to Some(content) only after complete assembly. Offsets outside the body or inside a surrogate
pair are InvalidParams; missing IDs are NotFound. A header that itself cannot fit the body-read frame is Rejected,
never truncated. A single body larger than 1 MiB is supported without raising the
WebSocket limit. Actual encoded chunks plus bounded JSON-RPC IDs/envelopes remain below that limit (JSON-RPC string
and numeric request IDs are limited to 128 characters). Private provider continuation data is never returned.

`sessions.get` returns header history or `historyHead` when even headers require ancestry paging.
`messages.ancestors {head, stopBefore?, maxMessages?:64, maxBytes?:786432}` returns transcript-order **headers** plus
`next`, the preceding parent ID. Continue from that fixed immutable head, prepending pages. The server enforces
1–64 objects / 1024–786432 bytes including its envelope allowance; missing ancestry is NotFound and an individually
oversized header is Rejected, never truncated. This legacy ancestry adapter scans inventory, unlike `messages.read`.
The JVM convenience client's explicit loadSession/readHistory requests hydrate their selected bodies for terminal
rendering; event subscriptions remain header-only. The browser repository fetches bodies only on inspection/expansion,
shares duplicate reads, serializes different IDs, and keeps header and complete indexes using the same snapshot type.
Graph search is metadata-only (ID, role, author, session title), not implicit full-text downloading. The Messages page
uses a temporary paged All subscription; legacy `messages.list` is still an explicit unpaged header result.

`messages.page {before?: {timestamp: Instant, id: MessageId}, limit?: 32, graph?: Boolean, parent?: MessageId, head?: MessageId}`
returns `{messages: [MessageSnapshot], next?: {timestamp: Instant, id: MessageId}, graph?: [Detail]}`. It uses the
same initialized viewer authorization as `messages.list` and returns persisted public headers (`content` omitted),
including detached but not pending messages. `limit` must be 1–32. By default it browses all messages; `parent`
restricts the page to direct children. Both use descending timestamp and then descending ID, and seek at most
`limit + 1` candidates. When more remain, pass `next` as the exclusive `before` cursor with the same scope.
An absent `next` in these modes indicates exhaustion at query time, not a fixed inventory snapshot.

`head` instead walks stored parent IDs starting at the head, without an inventory scan. It cannot be combined with
`parent` or `before` and never returns `next`; continue with the last header's `parentId` as the new `head`.
An unloaded parent is not a root. A missing message on the requested ancestry is NotFound.

`graph: true` adds details in message order: `{id, childCount, sessions: [{id, title?}], moreSessions, pairedWithParent}`.
`childCount` counts persisted direct children; `sessions` contains up to eight current head pointers sorted by session ID,
with `moreSessions` indicating overflow. `pairedWithParent` is true only for a tool result that matches its immediate
parent tool call by ID, name and workspace. No bodies or additional private fields are returned. The encoded response,
including graph details, cursor and JSON-RPC envelope, is capped at 256 KiB. If the first entry cannot fit, the
request is Rejected rather than skipping it.

### Bounded terminal-result transport

`turn.submit`, `turn.generate` and `branches.submit` preserve their domain results, including complete `AgentResult.text`.
If the encoded terminal result exceeds 256 KiB, the RPC result is instead `{continuation: token}`. Read that fixed
completed JSON through `events.read` and decode the original TurnOutcome/GenerationOutcome/BranchOutcome only after full assembly;
branch `newMessages` remain headers. Both clients implement this transport envelope. Reading a result never reruns a
mutation. Partial chunks never populate repository caches or publish a terminal outcome.

Before authoring admission, a connection reserves one of **8 terminal-result slots**, matching existing request-worker
concurrency. Each slot retains at most **32 MiB escaped encoded text**, independently of the 32 MiB event-page budget,
and uses the same EOF/5-minute expiry/disconnect cleanup. Busy at reservation is a known pre-execution rejection. A
completed result too large to retain is InternalError/unknown outcome, **not** a known safe rejection; transfer loss or
expiry similarly requires existing recovery/review rules and never authorizes automatic mutation replay. No result
text is silently truncated. Raw `agents.invoke` remains an explicit full-message contract with its existing frame
constraint, not this snapshot/result-envelope contract.

The wire methods are `events.subscribe`, `events.read`, `events.subscriptions`, `events.unsubscribe`, and `events.update`; the previous graph-prefixed
method names have no compatibility aliases. Global scope remains the default; session scope is additive.

### New Chat before Send

Choose an opaque safe `SessionId` in the client (for example `chat-<uuid>`), preserving an explicit user-selected name
when supplied. Register the local nonce handler and subscribe with `SubscriptionScope.Session(id)` **before** sending
`TurnSubmit.Target.New(Some(id))`. The empty waiting baseline does not execute anything. Real server-issued prompt,
agent tool call (`role: "tool_call"`), tool output (`"tool_result"`), and assistant observations carry their actual IDs
and timestamps as storage/live handlers run; they do not wait for the terminal `turn.submit` response. The prompt is
persisted/published before agent execution starts, and managed checkpoints advance canonical heads during execution.
The terminal response still owns completion/errors and unknown acceptance, not transcript discovery. A name collision
or failed submit is not successful creation; do not retry/replay authoring automatically. The browser reconnects and
resubscribes eligible feeds after transient loss; JVM recovery remains explicit. No durable replay cursor or event journal
is introduced.

The stream is ephemeral and application/master-local: no durable cursor, historical replay, cross-process filesystem
watch, or persistence-format migration. Direct external-process writes are outside this in-process dispatcher.

## Enabled requests and results

| Method | `params` | `result` |
| --- | --- | --- |
| `initialize` | `{clientName: String, userId?: UserId}` | `{serverInstanceId: String, identity: Identity, methods: [String], notifications: [String], maxBlobChunkBytes: Int, configuredAgentIds?: [AgentId], defaultAgentId?: AgentId, speech: [SpeechSettings], defaultTTS?: {voiceId?: String, autoRead: Boolean}}` |
| `sessions.list` | `{}` | `[SessionSummary]` |
| `sessions.page` | `{after?: SessionId, limit?: Int}` | `{sessions: [{id, head?, title?, archived}], next?: SessionId}` |
| `sessions.get` | `{sessionId: SessionId}` | `SessionSnapshot` (may defer large history) |
| `sessions.state` | `{sessionId: SessionId}` | `SessionState` (metadata/head only) |
| `sessions.rename` | `{sessionId, expectedRevision, title: String or null}` | `SessionState` |
| `sessions.moveHead` | `{sessionId, expectedHead: MessageId or null, head: MessageId, confirmRecovery?: Boolean}` | `SessionState` |
| `sessions.create` | `{name: SessionId, head: MessageId}` | `SessionState` |
| `messages.ancestors` | `{head, stopBefore?, maxMessages?, maxBytes?}` | `{messages, next?}` (bounded immutable page) |
| `messages.list` | `{}` | `[MessageSnapshot]` (headers; legacy unpaged) |
| `messages.page` | `{before?: {timestamp, id}, limit?: Int, graph?: Boolean, parent?: MessageId, head?: MessageId}` | `{messages, next?, graph?}` (bounded headers) |
| `messages.read` | `{id: MessageId, offset?: Int}` | `{header: MessageSnapshot, offset, text, total, eof}` |
| `events.read` | `{token: String, offset?: Int}` | `{offset, text, total, eof}` (complete JSON continuation) |
| `sessions.activity` | `{scope?: SubscriptionScope}` | `{streamId, activity: {revision, running: [SessionId]}}` |
| `events.subscribe` | `{nonce: String, scope?: SubscriptionScope, activity?: Boolean}` (nonce: unique printable ASCII, 1–128 characters) | `EventsSubscribe.Result` (below) |
| `events.subscriptions` | `{}` | `[{subscriptionId, streamId, nonce, scope, startSequence}]` (connection-owned, no payloads) |
| `events.unsubscribe` | `{subscriptionId: String}` | `{}` (idempotent, connection-owned) |
| `agents.list` | `{}` | `[AgentId]` |
| `skills.list` | `{}` | `{skills: SkillSummary[], diagnostics: SkillDiagnostic[]}` |
| `skills.read` | `{name: String, section?: String}` | `{skill: SkillSummary, content: String, sections: String[], metadata: object}` |
| `agents.skills` | `{agentId: AgentId}` | `{skills: SkillSummary[], modelDiscoveryAvailable: Boolean}` |
| `skills.availability` | `{name: String}` | `{agents: SkillAgentAvailability[]}` |
| `agents.invoke` | `{agentId: AgentId, input: Message, actingAgentId: AgentId}`; no session controls | `Message` (recipient's response payload) |
| `speech.synthesize` | `{voiceId: String, text: String}`; operator-only, bounded plain text | `{wavBase64: String}`; complete bounded WAV, no persistence |
| `blobs.list` | `{}` | `[BlobId]` |
| `blobs.read` | `{blobId: BlobId, offset: Long, maxBytes: Int = 65536}` | `{blobId: BlobId, offset: Long, dataBase64: String, totalBytes: Long, eof: Boolean}` |
| `blobs.upload` | Discriminated command (below), no session ID | Discriminated result (below) |
| `providers.list` | `{}` | `[{id: String, providerType: "OAI" | "ChatGPT", credentials: "not-applicable" | "logged-out" | "configured"}]` |
| `providers.login.start` | `{providerId: String}` | `{attemptId: String, authorizationUrl: String, expiresAtMillis: Long}` |
| `providers.login.complete` | `{attemptId: String, redirectUrl: String}` | `{restartRequired: Boolean}` |
| `providers.login.cancel` | `{attemptId: String}` | `{}` |
| `diagnostics.request` | `{sessionId: SessionId}` | `{providerRequest?: JsonObject}` |
| `branches.submit` | `{parentId: MessageId, agentId: AgentId, task: {prompt: String}, actingAgentId: AgentId}` (strict fields) | `BranchOutcome` (one terminal response, no session) |
| `turn.recover` | `{recoveryId: String}` (canonical lowercase UUID) | `{status: "running" | "succeeded" | "failed" | "unknown", sessionId?: SessionId}` |
| `turn.generate` | `{source: SessionId, mode: GenerationMode, expectedHead: MessageId, agentId: AgentId, actingAgentId: AgentId, recoveryId?: String}` | `GenerationOutcome` (one terminal response) |
| `turn.submit` | `{target: SubmitTarget, agentId: AgentId, task: AgentTask, actingAgentId: AgentId, expectedHead?: MessageId, resetContinuation: Boolean = false, recoveryId?: String, clientCapabilities?: ClientCapabilities}` | `TurnOutcome` (one terminal response) |

Existing domain types/codecs are reused. IDs encode as strings: safe path-segment `SessionId`, `sha256:` plus
64 lowercase hex characters for `MessageId`, canonical lowercase UUID for `BlobId`. Timestamps use ISO-8601 `Instant`.
Collections encode as arrays. Protocol-local codecs do not alter storage formats.

- `Identity = {id: UserId, role: "viewer" | "operator", agentIds: [AgentId], admin: Boolean = false}`; owned acting agents are separate from configured recipients.
- `SessionSummary = {id: SessionId, messageCount: Long, agentIds: [AgentId], meta?: SessionMetadata, info?: SessionInfo}`. Inventory includes the same optional metadata and description as session snapshots; legacy records may omit them.
- `SubmitTarget = {kind: "new", name?: SessionId} | {kind: "existing", sessionId: SessionId}`. The target is mandatory; legacy top-level `sessionId` is rejected. `expectedHead` is valid only for existing targets.
- `AgentTask = {prompt: String}`; `AgentResult = {agentId: AgentId, text: String}`.
- `ClientCapabilities = {markdown, mermaid, latex, images, video, audio, interactiveHtml}` (all required booleans).
  `turn.submit.clientCapabilities` carries the complete rendering snapshot, scoped to the conversation's accepted
  ancestry, not to the connection or `initialize`. A first or changed snapshot is stored as a server-generated
  rendering `Directive` immediately before the user prompt in the same append, before inference. Omission or an
  equal snapshot appends only the prompt and retains the previous guidance. Managed inference uses only the latest
  rendering Directive on the selected ancestry, including when continuing or regenerating from saved history.
  Plain text is always available, including `diff`, `git-patch`, and `scala` snippets as text. Those snippets do not
  imply Markdown or any special renderer. The snapshot does not grant tool permissions.
- `Message = {id: MessageId, data: {agentId: AgentId, parentId?: MessageId, timestamp: String, payload: MessagePayload}, inference?: InferenceMetadata}`.
  The shared codec verifies `id` against the canonical encoded `data`; payload variants retain their existing tagged JSON.
- `InferenceMetadata = {turnId: TurnId, executionId: String, providerId?: String, model: String, usage?: ModelUsage}`.
  `turnId` is the host-only `AgentTurnRequest` identity, also used in native debug capture filenames and metadata;
  it is never sent in provider request JSON.
  This is best-effort metadata for one native model response, not an exact ledger or session total. `ModelUsage` contains
  optional normalized nonnegative token counters; absent values remain unknown, not zero. Input includes cached input.
  Only one generated message owns the response metadata. Hashing still covers `MessageData` only, and replay/rebase
  retains existing request identities. New `agents.invoke` input cannot supply trusted inference metadata; its optional
  inference field is ignored on new input, while storage replay retains previously stored metadata. Single/batch replay
  observations also use that canonical stored envelope rather than omitted or replaced caller metadata. No raw provider
  usage or opaque reasoning is included in accounting metadata.
  See the [usage plan](../docs/OPENAI_USAGE_IMPLEMENTATION_PLAN.md) for counter semantics and unsupported call paths.
- `SessionSnapshot = {id: SessionId, agentIds: [AgentId], messages: [MessageSnapshot], meta?: SessionMetadata, info?: SessionInfo, historyHead?: MessageId, canContinue?: Boolean, toolRecovery?: ToolRecovery}`.
- `SessionState = {id: SessionId, agentIds: [AgentId], messageCount: Long, head?: MessageId, meta?: SessionMetadata, info?: SessionInfo, canContinue?: Boolean, toolRecovery?: ToolRecovery}`. No transcript fields.
- `SessionMetadata = {createdAt?: Instant, updatedAt?: Instant, archivedAt?: Instant, revision: Long}`.
  Storage assigns these values. The durable revision and update time track info/archive changes only, independently
  of message-head changes and the process-local `EventSession.revision`. Legacy records may have no metadata or unknown dates.
- `SessionInfo = {title?: String, parentSessionId?: SessionId, goals?: String, status?: String}`.
  Status is descriptive text, not an execution state or archive flag; parent lineage is fixed at creation.
- `MessageSnapshot = {id: MessageId, agentId: AgentId, parentId?: MessageId, timestamp: String, role: String,
  content?: String, blobIds: [BlobId], toolName?: String, executionEnvironment?: String, loadedSkills?: [String], inference?: InferenceMetadata, phase?: AssistantPhase, toolCallId?: String, artifact?: WasmArtifact}`.
  Assistant headers and events may include `phase: "Commentary" | "FinalAnswer"`. Missing phase means unknown, not
  evidence of completion. It describes the purpose of that text segment, not the status of the whole inference.
  `loadedSkills` contains the sorted canonical skill/section references introduced by a successful skill-load result
  in this message (empty for other payloads). Headers and live events include references, never skill contents.
  Clients can deduplicate these references along a selected message's ancestry to display its loaded-skills list;
  this is not the server catalog or a guarantee about skills retained after context compaction.
- `ApplicationError = {code: String, message: String}` with safe display text, never provider errors, credentials,
  filesystem paths or stacks. Transcript/tool text may itself contain sensitive material.

`sessions.list` is **metadata-only**: it returns summaries, never message arrays, message IDs, transcript text or
attachment references. A client listing sessions must not fetch every session's history to render the inventory.
Request selected history explicitly with `sessions.get` or session-scoped `events.subscribe`. This is separate from
`messages.list` and global `events.subscribe`, which intentionally include message snapshots; the latter is not a
metadata-only session-list subscription. Chat receives an initial inventory baseline and metadata changes through its
independent inventory subscription. Terminal replies, failures and background turns do not trigger `sessions.list`.
Explicit refresh/reconnect renews the appropriate read subscriptions. If publication lags a successful terminal reply,
Chat first waits up to two seconds for the ordered live feed. Only a genuinely stalled/unpublished outcome triggers one
fresh scoped baseline, not a whole-inventory read. Normal reply-before-event ordering does not reload history.

`sessions.page` is an initialized, read-only seek over all persisted session pointers, including empty and archived
sessions. It returns only the ID, current head if present, stored title if present, and archive flag; it reads no
message history or full inventory. IDs are ascending, strictly after `after` (the cursor need not identify a stored
session). `limit` defaults to 32 and must be 1–32; unknown parameters are invalid. The UTF-8 encoded JSON-RPC
response, including its envelope and cursor, is capped at 256 KiB. When more pointers remain, `next` is the last
returned ID; pass it as `after` to continue. An exhausted page has no `next`. If the first pointer cannot fit, the
request returns Rejected instead of skipping it. Pages reflect current pointers, not a frozen inventory snapshot.

Snapshots expose public text/attachment references, not opaque `ProviderContinuation`. They never fabricate stored
messages or change persisted history. Listing order remains sessions/agents/blobs by ID, all messages by timestamp
then ID; session messages are in transcript order. Canonical events carry the same optional metadata/info as snapshots,
including updates with no newly appended messages. General info/archive mutation remains an in-process Orchestrator API;
only the title-specific `sessions.rename` mutation is exposed remotely. Missing update info preserves the existing object; supplied info replaces it in
full. Changes require the expected durable metadata revision. Archive/unarchive is explicit and does not block execution.
Domain-level `fork(at, target)` creates a new session at a stored message with fresh unarchived metadata. Participants
are the distinct authors of its ancestry; no source-session lineage or description/status is inferred. It does not
check another session's current head and is not an execution retry. The declared `sessions.fork` RPC remains disabled.

`blobs.read`: offset must be nonnegative and no greater than size; maxBytes is 1..65536 decoded bytes. At EOF, data
is empty and eof true. Decode each base64 chunk independently and advance by decoded bytes. Binary frames remain unsupported.
Normal reads/listing never wait for in-flight uploads; staged bytes are invisible.

## Provider administration and browser login

All four `providers.*` operations require an initialized configured Operator, including listing. This uses the same
trusted-environment policy as execution, **not an authenticated admin role**. Protect direct and proxied network access;
anyone able to claim a user can replace provider credentials. Both the browser and connected terminal expose safe
provider listing and profile-scoped login over the existing socket when these methods are negotiated.

Listing reads the server's current explicit config and returns presence-only summaries; it never tests credentials,
returns tokens/endpoints, or selects/executes an agent. This first version manages login for existing ChatGPT profiles
only. Edit the private configuration separately to create profiles. No credentials are read from Pi or Codex files.

Start validates the profile and returns the OpenAI authorization link, an opaque attempt ID and Unix-millisecond
expiry. PKCE verifier and expected state stay on the server. Attempts belong to the **exact connection**, not the
claimed name: another same-name connection cannot complete or cancel them. A new Start replaces that connection's
previous pending attempt. There are at most **64** pending attempts per configured application, expiring after
**15 minutes**, with scoped periodic cleanup and disconnect cleanup. Capacity exhaustion is Busy.

The user opens OpenAI in their browser and pastes the full final
`http://localhost:1455/auth/callback?code=...&state=...` URL into the web form or hidden terminal callback prompt. The localhost page may fail to load;
copy its address anyway. Do not paste it into chat, logs or a shared document. Complete consumes an owned attempt
before exchanging the code, checks expiry and delegates strict callback/state validation to the existing OAuth flow.
Failed authorization also consumes the attempt; no mutation is automatically replayed. Callback text is limited to
**16,384 characters**, attempt IDs to **64**, and Start provider IDs to **1,024**. Unknown, expired, consumed or foreign
attempts return NotFound; authorization failures return a fixed Rejected error without OAuth error contents.

Cancel is idempotent cleanup of a still-pending owned attempt; it does not cancel an exchange already admitted.
Authentication is interruptible. After successful authentication, latest-target revalidation and private atomic
credential persistence and runtime activation finish without interruption. A removed/converted/untrusted profile is never recreated or given
credentials. Lost replies are uncertain: reload providers before manually starting again. Presence alone does not
prove that an uncertain reconnect succeeded. Browser and JVM completion waits are not subject to the short read timeout;
OpenAI exchange itself has the existing 30-second deadline.

Success changes only the selected profile's credentials and preserves other configuration (including YAML comments).
The standalone configured application then atomically publishes a fresh connection for that runtime profile,
invalidates its dependent configured agent bindings, and returns `restartRequired: false`. Subsequent lookups share
the new connection and isolated refresh state; in-flight callers keep their previous connection. Unrelated providers,
registered users, storage, prompts, model settings and already-rooted filesystem capabilities are unchanged. No
browser reconnect or agent reselection is required. Disk save and activation share a commit lock so concurrent
logins publish in the same order. A delayed refresh on a previous connection cannot overwrite the new generation.

A save-only application, or a profile absent/incompatible in the running snapshot (e.g. externally added since
startup), returns `restartRequired: true`: credentials are durable but the server must restart before using them.
Clients must not claim live activation in this case. No general config watcher/reload, logout or token export is
added. Automatic token refresh during inference is separate, remains in memory only, and may rotate the refresh
token; never assume the disk credentials are still usable after a later server restart.

TRACE redacts login request params and OAuth response fields, including batches and escaped field names. Tokens never
appear in protocol results. The web UI holds callback text only in transient memory, clears it on submit/tab exit,
and never writes it to browser storage. Use HTTPS/WSS or a secure tunnel for access beyond a trusted local machine.

## Generic binary upload

`blobs.upload` uses explicit `command` and `status` discriminators. Only initialized configured operators may use it;
viewers/unconfigured connections get Forbidden and uninitialized connections get Unauthorized. An active upload is keyed by
its `BlobId` and owned by the exact connection, **not** its claimed user ID. Another connection cannot append, complete or abort it.

Example params/results (enclose each in the usual JSON-RPC request/response):

```json
{"command":"begin","blobId":"00000000-0000-0000-0000-000000000001","totalBytes":3}
{"status":"begun","blobId":"00000000-0000-0000-0000-000000000001"}
{"command":"append","blobId":"00000000-0000-0000-0000-000000000001","offset":0,"dataBase64":"AQID"}
{"status":"appended","blobId":"00000000-0000-0000-0000-000000000001","nextOffset":3}
{"command":"complete","blobId":"00000000-0000-0000-0000-000000000001"}
{"status":"completed","blobId":"00000000-0000-0000-0000-000000000001"}
```

`{"command":"abort","blobId":"..."}` returns `{"status":"aborted","blobId":"..."}`.
Every command and acknowledgement uses the same canonical lowercase UUID `BlobId`, which is also the stored blob identity.
Begin echoes the supplied ID; it does not allocate a second identity. It reserves the ID and declared length;
active/stored duplicate IDs yield Conflict. Empty blobs use Begin(0)
then Complete without Append. Append requires a nonempty decoded chunk of at most **65536 bytes**, the exact next byte
offset, and no overrun of the declared total. It accepts only canonical padded standard base64 (padding only when
required), bounded to **87384 characters before decoding**, then validates decoded size and canonical re-encoding.
Invalid base64/encoding bounds yield InvalidParams; invalid offset/chunk/total/incomplete completion yield Rejected.
Rejected commands retain the prior upload state but do not refresh its inactivity deadline.

Fixed staging limits, defined as constants in `BlobUploadLimits`:
**16** active uploads, **4 MiB** per upload, **16 MiB** aggregate declared-byte reservations, **10 seconds** inactivity
since Begin/last accepted Append, **60 seconds** absolute lifetime from Begin (never refreshed), and **2 minutes**
for invocation dependency reads. A 960044-byte file fits in multiple chunks.
These are staging-content/reservation limits, not a total JVM heap cap: bounded transport frames/decoding and copying
have additional overhead; completed Storage content follows existing storage/read semantics. Capacity exhaustion is Busy.

Complete requires all declared bytes and succeeds only after Storage publication. The filesystem backend forces the
full temporary file, publishes with an exclusive hard link (never replacing an existing ID), and forces its directory.
It requires filesystem hard-link/directory-force support; unsupported operations fail safely, with no fallback to direct
partial writes. Reads/restarts ignore temporary filenames. File cleanup after publication is best effort; a crash can
leave ignored temporary files. Existing root ownership/semaphore rules still apply. This is not a multi-file/message
transaction or a new recovery/garbage-collection service, and it cannot detect partial files from older implementations.
Publication remains uninterruptible for the legacy Complete operation, but runs outside the upload-registry permit.
Registry bookkeeping reserves identity/bytes until definitive completion; storage lookups in Begin/Read also run outside
that permit. A filesystem storage mutation permit may still be held by the actual publication. Committing identity and
bytes remain reserved until its definitive outcome and do not expire mid-publication. Idle/absolute upload deadlines
are not physical I/O deadlines. Legacy Complete request workers still wait uninterruptibly; the live-audio path instead
transfers publication ownership to bounded application commit slots, as documented below.

Before commit admission, Abort, expiry and disconnect discard unfinished bytes and fail existing dependency waiters with a typed reason;
storage failure also fails waiters, never with partial bytes. Commands for inactive or foreign uploads return NotFound.
Terminal uploads have no retained replay ledger. Complete/Abort/disconnect admission races serialize (publication itself is outside the registry permit): successful publication
cannot be undone by later Abort. Errors/logs contain no uploaded bytes; transport TRACE redacts `dataBase64` in both
directions (including batches) and omits malformed JSON payloads.

Storage owns staging and implements shared `BlobOps`, forwarded unchanged by Orchestrator. Its
`readBlob(blobId, awaitTimeout = Duration.Zero)` returns completed blobs immediately; zero timeout returns missing
for active/missing content. A positive finite timeout waits only for a known active upload, outside storage/registry
permits; unknown IDs fail immediately. Negative/infinite timeouts are invalid. Timeout abandons just that waiter,
not the upload. `beginBlobUpload(blobId, totalBytes)` returns a `BlobUploader` capability with `blobId`, `append`,
`complete` and `abort`; there is no owner argument or second upload identity. The server holds a connection-local
`Map[BlobId, BlobUploader]`: Append/Complete/Abort resolve only there, never by global ID lookup. Disconnect is
serialized with Begin and aborts that connection's unfinished capabilities. Terminal capabilities are removed
on completion/abort and by bounded dependency cleanup even with no further traffic. Storage releases staging
buffers, reservations, waiters and timers on every terminal outcome, including publication failure and automatic expiry.
`agents.invoke` uses an explicit bounded read timeout; there is no separate RPC await endpoint. Uploads never create sessions or messages,
mutate Message/AudioAttachment, or run an agent/provider. Stored blobs can be orphaned: later message/invocation failure
cannot undo a completed upload. Abort cleans upload resources only, not agent execution.

**No automatic retry, replay, resume or reconnect promises.** A new Begin may reuse an unstored BlobId after cleanup,
but stale commands from the same connection cannot be distinguished from commands for that new upload. Use a fresh
BlobId if old commands may still arrive; internal timers and captured dependency waiters never retarget a new upload.
Await each Append response and use `nextOffset` for the next command; do not pipeline unordered chunks. Lost Complete responses may leave a fully stored blob; query ordinary
reads/listing rather than assuming a safe retry. Browser dictation uses these commands as described in
[web-harness](../web-harness/README.md#dictation).

## Local speech (optional)

The operator's `initialize` result includes `speech: [{voiceId, model, voice}, …]` in ordered `tts` configuration order. Viewers receive an empty list and cannot synthesize. Keys are opaque and configuration-scoped; refresh on reconnect and invalidate stale choices without silently selecting another engine. No provider endpoint or credentials are advertised. Clients using the retired `agentId` discovery field must update with the server.

Optional `initialize.defaultTTS` is only for the connected operator. Its `voiceId` references the advertised entry matching the configured provider and voice. If the local provider is configured without a voice, the server selects that provider's first entry in `tts`. An omitted `voiceId` means browser speech, even if `speech` is empty. `autoRead` initializes playback of future completed replies only. Without `defaultTTS` the client keeps its usual browser preference.

`speech.synthesize` params are exactly `{voiceId: String, text: String}`; result is `{wavBase64: String}` containing one complete validated mono 16-bit PCM WAV. The caller supplies one nonblank valid Unicode plain-text segment (at most 500 code points and within the provider's 8192-byte encoded body limit). Prepare Markdown and segment long selections on the client. No actor, message ID, parent, session lookup, cache, synthetic agent, upload or blob download is involved. Nothing is persisted. Ordinary request IDs provide correlation.

At most two stateless syntheses run concurrently, each with a two-minute timeout. Errors are sanitized. A decoded WAV larger than 512 KiB returns typed error `-32020` before frame writing. A client may halve only that unplayed segment, with finite retries down to one complete code point. Never truncate, replay already-played text, persist a fallback or raise the unchanged 1 MiB WebSocket limit. If the combined batch exceeds the wire limit, oversized members receive errors instead of truncated results. Text/audio are redacted in traces and excluded from provider diagnostic captures. Stop/voice/chat/recording changes discard late replies and release transient buffers and object URLs.

For **intentionally saved audio**, configure `narrator: {agentType: TtsAgent, providerId: tts-kokoro, config: {voice: af_heart}}` under `agents`, then use ordinary authorized `agents.invoke` with a literal `User(text)`. This path works with `tts: []`; Read works with no TTS agent. Singular `providerId` and existing plural `providerIds` are alternatives, not combinable. Exactly one LocalTts provider and a nonblank voice are required. The whole bounded input (500 code points/8192 encoded request bytes) reaches synthesis once. The normal accepted input and child `AudioAttachment(blobId, Wav)` are persisted, with the configured agent as response author; the complete WAV is stored before publication and downloadable using `blobs.read`. The existing global `AudioAttachment` User role is unchanged. Direct-invocation failures may retain accepted input but never publish bogus audio or change a session head.

The configured narrator also supports ordinary `turn.submit` session turns. It synthesizes only the final User/Assistant text message, ignoring earlier history without deleting it. A non-text final message is rejected instead of falling back to older text. The same synthesis bounds apply. Generated WAV blobs are stored before referencing output is accepted/published, and the turn ends with the narrator's `AudioAttachment` without an empty Assistant message (`result.text` is empty). On failure, the accepted prompt may remain as the session head, but no bogus audio is published.

### Legacy speech stores

Stores used by the experimental `LocalSpeech-N` agents may contain `SpeechRequest` or `SpeechClip` records. Even detached records can prevent startup because `StorageStore.load` verifies every entry in `objects.jsonl`. There is no automatic migration.

Stop all writers, back up the store and review references with the store owner. Only detached legacy requests (including failed requests), their clips and exclusively owned WAV blobs are candidates for removal. Abort if retained references exist. Preserve unrelated messages, IDs, sessions, ordinary audio attachments and shared blobs. Do not delete the blobs directory or restart old playback clients. Verify the migrated copy opens with the new build before resuming writes.

## BloodCode and WebAssembly artifacts

`bloodcode` accepts only `{"code":"..."}`. An operator can request it through a configured agent using an explicit `ToolCall` in `agents.invoke`, or an agent can use it in a session. The trusted configuration selects `wasm` or `native`; the call cannot supply flags, paths, dependencies or an alternate target. See [server setup](README-SERVER.md#bloodcode).

A successful browser build stores the module before publishing its tool result. The public `tool_result` header includes `blobIds` and a bounded `artifact`. This is a build result, **not** a browser execution result. Native runs and failures have no artifact. The current manifest is:

```json
{
  "name": "Switches", "producer": "blood", "runtime": "blood-ui-v1", "entryPoint": "surface.wasm",
  "files": [{"name": "surface.wasm", "mediaType": "application/wasm", "size": 844468,
             "blobId": "00000000-0000-4000-8000-000000000001"}]
}
```

`toolCallId` correlates the result with a recorded `tool_call` of the same name on its ancestry. It is not a global lookup key. Identify a build by its **result message ID**. Use confirmed headers or `messages.read` to open a specific result, and `blobs.read` for the declared file (one import-free module, 1 byte to 8 MiB). Unknown runtime versions must not execute. Clients must not turn a pending event, an arbitrary blob, or text resembling a manifest into a runnable card. The provider receives result text, not files. There is no browser execution RPC: Viewers and Operators can both run readable apps locally, without granting write permissions.

## Independent agent invocation

`agents.invoke` handles one configured agent turn or an explicit tool call, not an agent loop, without requiring or creating a session. It is available only on configured
servers to initialized Operators; anonymous clients get Forbidden and unconfigured servers return MethodNotFound.
Params have exactly `agentId` (recipient), `input` (full Message) and `actingAgentId` (owned actor). Extra params, including `sessionId`,
`expectedHead` and `resetContinuation`, are InvalidParams. Message hash/field validation happens during decoding.
The input author must match the explicitly selected owned actor (Forbidden otherwise); network identity is already authenticated by the session.

The configured recipient determines what it supports and returns, subject to server-owned payload checks. Clients cannot submit a generated Blood artifact. An optional parent must already exist, but does not implicitly load parent history.
Unsupported agent audio capability and invalid configured recipients are rejected before saving input.
The input timestamp/content/id are preserved exactly, not replaced with a server-generated user message.

The core Orchestrator saves the input independently in message storage, awaits any referenced blobs with an explicit bounded `readBlob` timeout,
then supplies only its payload to an `AgentInvocation`. Successful execution saves the recipient's exact response payload
in a full `Message`, with the selected agent as author, a server timestamp and `parentId = input.id`.
No session history, prior provider continuation or session continuation policy is inherited.

The text-oriented `AgentRunner.invocation` adapter requests at most one agent turn and returns a non-blank `Assistant`
answer. Model-requested actions are rejected with guidance to use `turn.submit`; there is no transient tool-loop fallback.
`AgentExecution` is an opaque session-loop handle and cannot be invoked directly. The configured runner rejects incoming opaque
`Reasoning` continuations as server-owned; callers can submit a `Context` summary instead. Submitted `Instructions` do not
replace the native agent's immutable configured system instructions. History APIs continue using redacted snapshots.

A directly submitted `ToolCall` takes the runner's explicit tool-invocation branch, not a model turn. It resolves the
selected agent's effective capabilities, validates arguments and invokes the same registered/approval-wrapped tool,
with the configured budget deadline. The response is `ToolOutput` with the original call ID and tool name.
Unavailable tools, invalid arguments and approval denials become correlated tool-error output without executing the
implementation. Merely seeing a `ToolCall` in history, or submitting a `ToolOutput`, does not execute it.
No provider inference or session is needed for direct tools.

The restricted Scala tool key is `scalamode`, accepting `{"code":"..."}`. The browser's
[Scalamode page](../web-harness/README.md#scalamode) invokes it through this generic flow using **Run scalamode**.

Both input and final output are visible through `messages.list` and survive filesystem reopen. Neither creates a
session/sidebar conversation or advances an existing session. Message puts validate content addresses and existing
parent references; identical puts are idempotent, **agent execution is not**. Repeating the same invocation can call
providers/tools again and store another response. There is no request deduplication, automatic retry or replay ledger.

Send the invocation and subsequent upload commands as separate WebSocket documents: an invocation can wait for its
blob while later Append/Complete requests proceed on the same socket. Do not place the waiting invocation before its
own upload completion in a sequential JSON-RPC batch. Existing frame/worker bounds still apply; reserve capacity for
upload controls rather than saturating the connection with waiting invocations.

Failures use ordinary sanitized JSON-RPC errors, not `TurnOutcome`. Missing blobs are NotFound; aborted/expired/failed
dependencies reject execution; provider/defect/storage failures return safe errors. A failed input write prevents
execution; dependency/execution/output-write failures do not roll back an accepted input. Errors do not assert that
nothing was saved. The application owns admitted work beyond caller disconnect; disconnect may abort its unfinished
connection-owned uploads, but never provides general agent-execution cancellation. Shutdown stops owned work before
storage/tool ownership is released. Lost replies may hide completed work: inspect `messages.list` by the known input
ID and response parent before considering a **manual** repeat. There is no standalone status/cancel/diagnostics API.
The browser dictation adapter uses this method without the ordinary read deadline; the REPL does not expose an
independent invocation command. See [dictation](../web-harness/README.md#dictation) for UI gating, cursor insertion and discard semantics.

## Provider-request diagnostics

`diagnostics.request` requires initialization and the same trusted-environment Operator policy as configured execution;
it is not advertised to viewers or unconfigured servers. It accepts only a session ID, never a filesystem path.
The result's optional document includes existing capture metadata (`turnId`, `capturedAt`, provider/model) and the
actual diagnostic request payload. It never returns a server file path, HTTP headers or transport credentials.

Capture follows application-owned execution, including typed failures and defects, and survives caller disconnect.
For a multi-request turn it is the last captured provider request. A new execution clears its session's older capture;
while running, or if no capture was produced, the result is absent. A rejected admission/head/selection check does not
replace the earlier completed capture. Unknown sessions return NotFound.

Only the latest paths for 128 captured sessions are indexed in memory (oldest capture association evicted first).
Reconnect can resume/read the capture; server restart loses the index even if existing debug files remain. Deleted
files are absent; symlinks and corrupt/unreadable captures are rejected with sanitized errors. Reads are bounded to
256 KiB before JSON parsing; oversized input or encoded documents return Rejected without closing the socket.
There is no pagination, persistence index or arbitrary-file read API.

Existing capture redaction protects encrypted provider continuations and refuses inline audio. **This is not a general
secret scrubber:** conversation/tool text and model details remain sensitive. Limit authenticated access to trusted operators and use HTTPS for remote deployment. The REPL displays documents only on explicit `/debug request`.

## Sessionless branch submission

`branches.submit` requires an initialized configured Operator, an owned acting actor and a configured recipient.
Parent ancestry must be complete and hash-valid, with complete tool exchanges. Nonblank text only; the client cannot
supply history, executable code/handles, timestamps, session controls or prompt messages. The server saves the user prompt
once under the exact parent before running the same configured managed model/tool loop used by session submission.
No session is created (not even temporarily), joined, forked or published. Existing descendants and reasoning objects remain
unchanged. Provider request replay excludes inherited opaque continuations; new run-local continuations can be used.

`BranchOutcome` is discriminated by `status`:
- `succeeded`: `{parentId, promptId, head, result: AgentResult, newMessages: [MessageSnapshot]}`.
- `failed`: `{parentId, acceptance: "accepted" | "unknown" | "notAccepted", promptId?: MessageId, head?: MessageId,
  newMessages: [MessageSnapshot], error: ApplicationError}`. `head` is the last confirmed stored active head; an unknown
  failure does not prove no later objects exist. An attempted prompt ID can be known even if its put acknowledgement failed.

Definite preacceptance rejection uses JSON-RPC errors; prompt write uncertainty is not mislabeled notAccepted.
The application owns admitted work independently of a connection's wait. Clients never retry/replay it and have no short
read timeout for this method; configured execution budgets remain enforced. Pending writes drain and inventory is checked
before success, so the terminal head cannot refer to a missing generated object. Failures can expose verified saved partial
messages without leaking opaque continuations or provider causes. This is neither rollback/crash-atomic storage nor
exactly-once tool execution. Inspect `messages.list` after uncertain outcomes; no branch publication/recovery endpoint is added.

## Submission, continuation and failure semantics

`turn.submit` appends to a session (or creates a new one with its first prompt); `branches.submit` authors an unnamed, sessionless branch. `sessions.create` creates only a new session pointer at an existing message, without authoring messages or executing an agent. Its initial display title is `fork-<headMessageId>`; the graph supplies a bare UUID as its session ID.
The caller explicitly selects `{kind: "new", name?: SessionId}` or `{kind: "existing", sessionId: SessionId}`.
New validates ownership, recipient configuration/capabilities and parameters before allocating a session, then submits
its first prompt in that same application-owned operation. Generated IDs use a bare `<UUID>` from `SessionId.fresh()`;
optional caller prefixes use the same helper (for example `SessionId.fresh("portfolio")` → `portfolio-<UUID>`).
Names are safe IDs, not paths. A duplicate explicit name conflicts and is never treated as a resume. Existing never allocates a missing session.
`expectedHead` with New is InvalidParams. Both target variants use the same actor/recipient checks and runner.

Success and execution-failure responses carry the allocated session snapshot/ID whenever it can be established,
including a pre-acceptance execution failure. Allocation and message persistence are not a rollback transaction:
an interrupted or failed first submit may leave a recoverable empty session. Once a session is allocated, execution
is never retried by allocating another. The REPL and website send one New request for the first prompt and Existing
for later prompts. `/new [name]` and **New conversation** prepare local drafts only, without RPC or empty remote sessions.

The application owns work, not the socket. A short root-local storage mutex coordinates filesystem mutation/publication
and snapshot capture; **no provider/tool work is held under it**. Nonwaiting same-session turn exclusion rejects Busy
before a second prompt. Independent sessions/agents execute concurrently, not under a global agent/run gate.
Exactly one storage service owns a root; the cooperative standalone lease does not protect against legacy/uncooperative
same-root owners. Do not run those writers together. No crash transaction or external side-effect rollback is promised.

Under session admission, a supplied `expectedHead` must match the stored last message. Omitted/null skips the condition;
there is no invented “must be empty” condition. Busy/head/configuration rejection precedes prompt writes. The core
submission path alone saves the prompt once, then schedules ordered, asynchronous transcript saves before tools and after
each result; RPC never preappends input. Writes do not block tools or inference. Failed saves log errors and later snapshots
retry the unsaved suffix. Pending writes drain on completion, failure or cancellation; any remaining unsaved messages log a
warning. This is best-effort persistence: successful execution does not guarantee that every generated message was saved.

`resetContinuation: true` discards old opaque provider continuation from future requests, not visible transcript.
The server also resets on execution-binding change or unknown policy after restart. Resume asks for reset on the next
turn; the client sends no history offset or provider continuation. Later same-binding turns reuse the server boundary.
Remote UI runContext stays empty; public snapshots/deltas render original authors/content safely.

Terminal `TurnOutcome` is a discriminated **application result**, not a JSON-RPC envelope:

- `{status: "succeeded", session: SessionState, result: AgentResult}`.
- `{status: "failed", acceptance: "notAccepted" | "accepted" | "unknown", session?: SessionState, error: ApplicationError}`.

Terminal replies contain metadata/head and the execution result, never a transcript or `newMessages`. Live subscriptions
own transcript delivery; connected REPL clients explicitly read bounded ancestry deltas from the returned head.
There is no runId,
commandId, full-result ledger, cancel, tombstone, replay or exactly-once guarantee. The optional status-only recovery
contract below does not enable command replay or durable idempotency. An accepted typed failure
retains the prompt and earlier saved checkpoints and returns metadata and the last known head, not their messages. An invalid-message rejection before prompt admission on a known broken tool path returns `notAccepted` with
`tool_exchange` guidance. Missing accepted-session information alone is **Unknown**, never inferred NotAccepted. Defect/shutdown returns terminal Unknown with the best safely loadable metadata/head; absence is not rollback.
NotAccepted means known not persisted, Accepted means known persisted. Returned heads are last confirmed knowledge,
not a guarantee that an uncertain write cannot advance them.

Application-scope work survives disconnect; only the connection wait is interrupted. Terminal delivery uses an
application-owned Promise, including typed errors, defects, shutdown and already-closed-scope/startup races. Work and
its finalizers stop **before** storage/tool ownership and root lease release. Uncooperative finalizers can delay shutdown.
No full terminal-result registry is retained. Ctrl+C abandons local waiting only; it never issues remote cancellation.

### Manual generation from saved history

`turn.generate` runs the selected configured agent without accepting a new prompt. The Operator supplies an owned
`actingAgentId`, a source session, an `expectedHead` wire field, and one `mode`. The head is a freshness check only
for Continue; regeneration does not require the source to remain at that observed head:

- `{kind: "continue"}` runs in the source session at a nonblank user prompt or after a complete tool exchange for
  an unfinished task. `canContinue` on full session projections and scoped events describes history eligibility only;
  absent means false. It does not grant permission, report a failure, or indicate that the session is idle.
- `{kind: "regenerate", answerId: MessageId}` selects the last assistant text at a user-turn boundary on the source
  path, ignoring trailing reasoning. Commentary is never eligible. A reply without a phase can qualify by its position
  in the saved history. The server validates the full ancestry, nonblank text prompt and tool exchanges, then allocates
  a new session with a bare UUID ID and title `regenerate-<answerId>`, sharing history through that prompt without copying
  messages or moving the source head.

The server reserves admission for the source and execution session, rejects overlapping work as Busy, and validates
saved history. Continue also checks the observed head; regeneration instead explicitly calls `fork(promptId, target)`
followed by `generate(target, execution)`, without a source-head condition. The core `generate(session, execution)`
never creates a session or appends a prompt. It captures the current saved head internally for compare-and-set
publication, so a competing append is not overwritten. A new session or a different agent excludes
inherited opaque provider continuations. Existing tool outputs are history, not instructions to rerun those calls;
new agent decisions can still have external effects. Neither mode undoes earlier effects.

`GenerationOutcome` is `{status: "succeeded", session: SessionState, result: AgentResult}` or
`{status: "failed", session?: SessionState, error: ApplicationError}`. There is no prompt-acceptance field.
Use the returned session to refresh history even on failure: it may be a newly created destination. Busy, stale
Continue heads and ineligible history are pre-execution rejections. Retry after a known failure generates in that same
session; it is not a fork. Never replay a request whose outcome is unknown.

### Browser disconnect recovery

An Operator may include a fresh canonical lowercase UUID `recoveryId` with `turn.submit` or `turn.generate` and subsequently call
`turn.recover` from a new initialized connection authenticated as the **same user**. The actor is not the lookup owner;
ownership comes from authenticated connection identity. Another user's token returns Unknown without disclosing status.
The status-only registry admits at most **256** active/retained submissions globally. Running records never expire or evict;
terminal records expire **15 minutes after completion**, with cleanup on reads/admission. Full capacity rejects with Busy
before session mutation/execution. A retained duplicate ID conflicts before execution; this is not durable deduplication
and the ID must never be treated as permission to resend after Unknown/expiry. No prompt, transcript or error cause is retained.

Lookup returns Running, Succeeded, Failed or Unknown. For generation, Succeeded or Failed may include the destination `sessionId` for a fresh subscription. A defect/interruption is Unknown, not known nonacceptance.
Unknown also covers absence/expiry/restart or a request not observed by the server, and never authorizes an automatic retry.
The browser checks `serverInstanceId`, polls only this read endpoint while recovering, preserves the originating pending
turn across navigation and repeated disconnects, and restores canonical history via a fresh scoped subscription.
Recovered success alone cannot enable Send before that baseline. Recovered submission failure or unavailable status requires explicit history review. A known generation failure with a destination can show Retry after reloading that session. This does not recover branches, tool invocations or audio, persist browser drafts across reload, or expose
`runs.get`/`runs.cancel`/`commands.get` drafts. Older clients may omit `recoveryId` and retain existing behavior.

Without recoverable status, refresh `/history` for a known session, or inspect `/session list` and explicitly
resume the saved conversation if the first reply was lost. Another submission stays gated until explicit recovery;
there is no automatic authoring retry. An InternalError also means unknown, not proof that no session was allocated.
A lost submit response may still yield durable completion. Busy/stale-head retains current client
session/head; refresh before another manual attempt. There is no automatic reconciliation or safe replay claim.

Example request (one terminal result when the connection remains usable):

```json
{"jsonrpc":"2.0","id":"r3","method":"turn.submit","params":{"target":{"kind":"existing","sessionId":"s1"},"agentId":"bob","task":{"prompt":"Hello"},"actingAgentId":"user-fabio","resetContinuation":false}}
```

## Errors and disabled definitions

Standard JSON-RPC codes: -32700 Parse error, -32600 Invalid Request, -32601 Method not found,
-32602 Invalid params, -32603 sanitized Internal error.

| Code | Meaning |
| --- | --- |
| -32002 | Unauthorized / initialization required |
| -32003 | Forbidden / operator operation unavailable |
| -32004 | Not found |
| -32005 | Conflict / head mismatch, explicit name or identity collision |
| -32006 | Busy / same-session turn already active or upload capacity exhausted |
| -32007 | Rejected / invalid input, selection, upload/dependency or unavailable/oversized diagnostic capture |

For `turn.submit`, pre-execution rejections are JSON-RPC errors and execution failures use `TurnOutcome`.
`agents.invoke` uses ordinary JSON-RPC errors at every failure phase. Provider causes/stacks are not sent.
Unconfigured mutation endpoints return MethodNotFound. Malformed unidentifiable requests use null ID; notifications
receive no reply. Connection overload is a close, not a run-capacity/ledger API.

Tools are capability groups (`ToolKey`), while invocation `name`/summary `toolName` fields identify individual functions (`FunctionKey`). Existing call/result JSON and function names are unchanged. Each `ToolDefinition` exposes its name and a set of complete `FunctionToolDefinition`s.

`tools.list` accepts `{agentId}` and is available to initialized Viewers and Operators. It returns the selected configured
agent's effective tool groups after capability filtering and resolution-time tool wiring. Each entry has
`{name: ToolKey, functions: FunctionToolDefinition[]}`; groups and their functions are sorted by their respective keys.
Membership comes from the resolved tool catalog, never from function-name conventions. Each function contains `name`,
`description` and `inputSchema` in the shared model's JSON representation. This grouped response replaces the earlier flat
function array; deploy matching browser/server versions together. Scalamode definitions may additionally contain
`scalamode: {builtins, services}`, where each service has
`parameter`, `apiTypes`, `description` and optional `scalaApi` interface source. This is host-authored documentation of
that exact binding, not a global service registry or execution configuration. Absent metadata means unavailable; an empty
`services` list means no additional service is bound. Ordinary function JSON is unchanged. No endpoints, tickets,
dispatchers, artifact locations or runner metadata are serialized. It uses the same cached resolved generation as execution. Inspection may lazily initialize the local
adapter/context and run resolution-time wiring, but never runs inference, invokes a function, creates a session or writes
messages. Empty means no effective callable functions. Unknown/nonconfigured IDs (including human/presence and registered-only
agents) return NotFound; context-resolution failures return Rejected with a sanitized message. The browser's Agents page loads
schemas only on explicit **Tools** / **Retry tools** actions in **Inspect: [Tools] [Skills] [Instructions]**. Clicking
**Tools** again hides and discards the local result without sending a request; another inspection makes a
new read-only request against the server's effective context, not a reload of configuration or skill files.

### Agent instruction inspection

`agents.instructions` accepts strict `{agentId}` parameters and is available to initialized Viewers and Operators.
It returns `{instructions: String, tools: ToolsList.Tool[]}`. `instructions` is the complete final provider-neutral system
text, including configured guidelines, a fresh default-workspace snapshot when applicable, and effective skill catalog /
activation / search guidance. It uses `AgentTurnRequest.modelInput`, the same final-input projection as native execution.
`tools` contains complete effective schemas in the same grouped shape as `tools.list`, after account-level narrowing
(including the authenticated `gitCommit` grant). Schemas are sent separately to providers, not added to instruction text.

This explicit inspection reveals configured prompt text to existing trusted-client read users; agent summaries and
initialization still never include prompts. It excludes conversation history, client directives, loaded skill bodies and
provider-owned/internal instructions. Provider-free agents return empty instructions and tools. Unknown/nonconfigured IDs
return NotFound; resolution failures return Rejected with a generic message. Resolution may initialize adapters/validate
roots, but never invokes a tool, runs inference, creates sessions or writes messages. Prompt text is never abbreviated;
the existing maximum wire response size still applies (oversized results fail rather than returning a partial prompt).
The Agents page fetches only on **Instructions**, discards content on collapse/unmount/reconnect, and retries only explicitly.

### Skills inspection

The four skills inspection methods are available to initialized Viewers and Operators. They are read-only application
inspection endpoints, **not** invocations of the model-facing `readSkill` tool. They do not run inference, execute tools,
create sessions, write messages, inject instructions into conversation contexts or reread skill files.

- `SkillSummary` contains `name`, `description`, `disableModelInvocation`, `documentCount` (including `SKILL.md`),
  and optional string `author`/`version`. These are display fields, not permission grants. Catalog/agent descriptions
  are abbreviated to 256 UTF-16 units and summary author/version to 64 units to keep loaded catalogs within the wire
  bound even with JSON escaping. Diagnostic resource labels are also abbreviated to 64 units. Skill reads retain the
  complete description and complete structured metadata.
- `skills.list` returns the loaded startup catalog and discovery warnings (`SkillDiagnostic = {resource, message}`).
  Filesystem changes require server restart; listing again does not rescan disk.
- `skills.read` returns the main instruction body when `section` is absent, or the exact named supporting Markdown
  document when present. `sections` lists the loaded relative document paths. No arbitrary filesystem paths are accepted.
  `metadata` retains application-only structured sidecar data, including unknown fields; it is not part of model-facing
  catalogs or tool results. Source YAML comments and arbitrary scripts/binary assets are not inspection content.
- `agents.skills` resolves a configured agent using the same effective context as `tools.list`, including capability
  filtering and resolution-time wiring. `modelDiscoveryAvailable` reports whether automatic discovery has an executable
  skill reader. Available skills are not evidence that their bodies are already loaded in a conversation.
  `disableModelInvocation` means automatic model discovery is off; it is not a general permission denial.
- `skills.availability` reports each configured agent as `{agentId, available, error?}`. Individual context-resolution
  failures are represented as sanitized inspection errors rather than silently treating the agent as denied.

Like `tools.list`, agent-context inspection can lazily initialize a local adapter and its context. Unknown skills,
sections and nonconfigured agent IDs are rejected; inspection cannot widen an agent’s runtime access. Skill metadata is
optional. Invalid regular metadata sidecars produce diagnostics without dropping valid instructions; existing filesystem
symlink rejection remains in force.

Existing `SessionsFork`, `RunsGet`, `RunsCancel`, `CommandsGet`, `DiagnosticsMessage` and
`TurnStarted`/`TurnProgress` codec definitions remain **disabled drafts**, including their reserved fields.
They are not advertised, prerequisites for active submission, implemented controls or a promised roadmap.
Provider creation/editing, voice/human-interaction integration and public authentication remain separate pending work.
Provider listing/login is implemented over the existing WebSocket for browser and terminal clients.

## Validation

`YallmoProtocolSuite` freezes enabled shapes, optional fields/defaults and shared JVM/JS decoding.
`OrchestratorInvokeSuite` covers session-independent persistence on memory/filesystem storage, blob dependency waits,
invalid inputs, rejection of model-requested actions, persistence failures and interruption. `AgentsInvokeSuite` covers
authorization, direct tool execution, loop rejection, continuation privacy, owned lifetime/shutdown, and real same-socket
upload/invocation correlation. `ExecutionBoundarySuite` checks that application code cannot construct or directly execute
loop handles; session loops must enter through `Orchestrator.submit`.
The independent-invocation backend change was validated with **570 tests**, with **2 existing Scala-CLI integration skips**: core JVM 302,
core JS 15, protocol JVM/JS 26 each, server 157, web-harness 44; REPL test compilation also passed. Focused post-format
revalidation passed 127 checks and REPL test compilation. Subsequent browser dictation integration passed 59 Scala.js
checks and 51 Node checks (including the unchanged browser audio tests); see the frontend guide for synthetic-browser
smoke evidence and remaining real microphone/provider acceptance checks.
`OrchestratorWebSocketSuite` retains initialization/correlation/pending/deadline/disconnect/framing gates;
`ServerSubmissionSuite` covers actual durable execution, concurrent sessions, Busy/head checks, viewer denial,
disconnect, shutdown/lease ordering, closed scope, overload, continuation/restart policy and session-isolated
provider-request diagnostics (failure/reconnect/redaction/permissions/limits). Connected REPL suites
exercise negotiated capabilities, state retention/no replay and actual terminal submission to temporary configured
server storage with fake providers and no client-local bootstrap. See component handoffs for exact run counts/logs.

## Streaming live audio

This additive contract uses the existing authenticated `/rpc` text WebSocket. Initialized Operators see the four
audio methods and `audio.update` notification only when a `StreamingTranscriberAgent` is configured. Initialize returns
`streamingTranscribers: [{agentId, language, persistAudio}]` with per-agent defaults, never provider credentials. Configuration is
not a readiness claim: `audio.start` opens the engine and validates its Ready response. There is **no**
`audio.capabilities`. Batch `blobs.upload` / `agents.invoke` dictation is unchanged.

| Method | Named params | Result / semantics |
| --- | --- | --- |
| `audio.start` | `agentId`, `nonce`, optional `language` | `recordingId`, `maxChunkBytes:6400`, `maxRecordingBytes:960000`, `maxDurationSeconds:30`, after provider acceptance |
| `audio.append` | `recordingId`, `sequence`, `dataBase64` | `nextSequence`, after bounded admission, not inference |
| `audio.finish` | `recordingId`, `finalSequence` | empty result after finalization admission; final outcome is a notification |
| `audio.cancel` | `recordingId` | empty result; idempotent before commit, rejects cancellation after storage commit admission |

PCM is signed little-endian 16-bit mono at 16 kHz, not a WAV/media container. Chunks are nonempty even byte counts up to
6400. Start resolves the named streaming agent, not a global provider selection; omitting language uses its default.
The agent controls audio retention. Start nonce is 1–100 letters/digits/hyphens. Languages are `en`, `pt-PT`, `auto`; the selected engine may
reject a choice. Unknown parameter fields are rejected. Append sequence starts at **0** and must be contiguous.
Finish declares the last admitted sequence, or **-1** for an empty recording. Duplicate, missing, invalid or overflowing
chunks fail the recording. There is no automatic replay/resume/reconnect.

Example request (ordinary JSON-RPC response envelope omitted):

```json
{"jsonrpc":"2.0","id":"start-1","method":"audio.start","params":{"agentId":"Transcriber-SherpaOnnx","nonce":"audio-1","language":"pt-PT"}}
```

Register a nonce listener **before** sending Start: Started/Failed may arrive before its response. `audio.update`
params contain `recordingId`, `nonce`, a strictly increasing positive `sequence` and `update`, encoded by the shared
`YallmoProtocol.AudioUpdate` codec. Update variants:

- `Started(model)` confirms engine acceptance.
- `TextPartial(segmentId,text)` replaces provisional text for that segment; never append each revision blindly.
- `TextFinal(segmentId,text)` commits a segment once, preserving its partial's identity.
- `Persisting` signals end-only optional storage, not recording completion or a rollback promise.
- `Completed(transcript,storage)` is the single successful workflow terminal event. `storage` distinguishes
  `NotRequested`, `Saved(blobId)`, `Failed` (definite pre-commit failure), or `Uncertain(blobId)` (publication may still
  finish or its outcome cannot be established). The stable blob identity is for read-only reconciliation; do not retry
  publication or reuse it. A storage problem does not discard recognized text.
- `Cancelled` or `Failed(code,message)` are terminal. Failure messages are sanitized, not serialized Throwables.

`AudioRecordingId` and `AudioSegmentId` use canonical lowercase UUID string codecs following BlobId's validated-ID
convention, but are separate opaque types. A recording ID is not a session ID or authority on another connection.
A segment ID is stable across revisions/final and is **never a BlobId**. Envelope sequence, append sequence and stored
BlobId are semantically separate. Ignore stale recording/generation IDs and duplicate revisions. Preview notifications
are transient, connection-owned and absent from durable orchestration subscriptions/history. `events.subscribe` remains
independent and both kinds of notifications share a bounded serialized socket writer.

Finish drains accepted audio and requires explicit engine Completed; a socket closure, including code 1000, is never
successful recognition by itself. Cancel/disconnect before commit abandons RAM/unfinished uploads; after commit starts
a blob may remain even when no terminal event reaches the client. Nothing creates/submits a chat turn automatically.


### Live-audio storage ownership and expected rejections

After commit admission, up to four application-owned commit fibers may retain their original recording PCM reservation
and uploader staging until definitive completion/cleanup. A ten-second **response-wait** deadline returns
`Completed(transcript, Uncertain(blobId))`; it does not stop filesystem I/O. Disconnect stops only the connection waiter,
not its transferred commit. Application shutdown owns and waits for these fibers and can still be delayed indefinitely
by uninterruptible filesystem I/O. There is no detached daemon, automatic retry, second terminal audio event or false
rollback promise. Read the stable blob ID through `blobs.read` for reconciliation; a pending upload is not readable,
and a missing result while publication remains pending is not evidence that it can never be stored.

Audio-only expected RPC failures are sanitized: Busy (`-32006`) for duplicate/capacity Start, Rejected (`-32007`) for
configuration/recording/sequence/admission rejection, TimedOut (`-32008`) for audio deadlines. Malformed JSON params
retain standard InvalidParams. Unexpected failures remain InternalError. Legacy session/blob mappings are unchanged.
