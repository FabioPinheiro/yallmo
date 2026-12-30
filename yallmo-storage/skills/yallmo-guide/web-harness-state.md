# Yallmo Web Harness State

`MessageRepository` is an application-scoped ZIO service with private header and complete-message indexes using the same `MessageSnapshot` type.
Confirmed observations merge headers without fetching bodies or overwriting complete content; pending objects and chunks never enter the complete cache.
`get(id)` shares duplicate reads, serializes different IDs, and caches only fully assembled `Some(content)` (including `Some("")` for an empty body).
Connection changes invalidate both indexes and pending reads; closing the application releases its observer and workers.

```text
confirmed headers/replies ──► MessageRepository ◄── get(id) ── Application
                               │         │
                         headersById  messagesById
                                         │
                                   complete hit ──► return
                                         │ miss
                                 messages.read chunks
                                         │
                                 assemble, cache, return
```

## Session-scoped turn ownership

`ChatModel` is application-owned. Its pending-turn map is keyed by the captured source conversation, not by the active composer or mounted view. Independent session submissions and Continue/Regenerate operations may overlap; only the affected source's authoring controls wait. An unnamed composer receives its stable session key before its first submission, leaving the empty-key draft reusable. A named New composer also checks that stable key so it cannot overwrite an existing pending turn.

Each terminal callback removes only its own pending entry and preserves other drafts, subscriptions and executions. Regeneration retains its own captured destination-navigation callback. Canonical transcripts still come only from scoped event feeds; a background completion does not select or reload an unrelated active session. Sidebar Running/Recovering indicators are per session. Starting a new conversation, Graph authoring in another session, and dictation in an idle session are not blocked by background Chat turns. Active voice capture still has its existing shared microphone/composer guard; unnamed branch and Scalamode execution retain their own execution guards.

Disconnect recovery polls the read-only status endpoint independently for every interrupted turn, with per-source in-flight reads, retry counts and cancellable timers. Finishing one recovery never cancels another. Reconnection invalidates all old callbacks/timers; a changed server instance or unavailable status requires review only for the affected conversations. Authoring requests and recovered completion/speech events are never replayed. The server remains the authority for same-session Busy rejection, including conflicts from other clients and regeneration's destination session.

## Server-observed session activity

`OrchestrationEvents` owns the ephemeral admission set and atomically publishes its changes; `ServerExecutionService`
uses this same authority for Busy checks, diagnostics and release finalizers. Whole-turn activity is independent of
canonical transcript revisions, provisional messages and historical tool-recovery hints. Regeneration reserves both
source and destination, including before the destination is created; conflicting head moves share admission.

The read-only `sessions.activity` method advertises support. `events.subscribe(activity=true)` includes a revisioned
activity baseline and payload-free activity changes, filtered by the existing authorized scope. Activity revision is
separate from pointer revision and per-subscription sequence: bootstrap activity fences stale buffered start/release
updates without discarding independent message events. Legacy subscriptions remain unchanged; no new kinds are sent
without opt-in. Baseline activity IDs paginate with the same captured revision.

`ChatModel` owns an additional metadata-only activity subscription for its application lifetime, independent of
Chat/Graph mount, visibility and Graph's Live checkbox. It starts after configuration and stops on disconnect/close.
This adds one of the connection's eight bounded subscriptions, not a global transcript feed. `ChatState.running` and
`activityReady` describe observed server ownership; they never create `ChatPendingTurn`, recovery tokens, local timers,
completion navigation or Auto-read. Sidebar and Chat/Graph authoring gates combine observed activity with local
pending ownership, checking the affected session only. Unknown activity gates conflicting controls until a fresh
baseline; a failed feed retries a read-only subscription once and offers explicit reload/reconnect after exhaustion.
Unrelated idle sessions and New conversation remain usable while a different session runs. Draft editing is retained.

Release can occur with no pointer event, so the selected session's tool-recovery observation is checked again after
release. Disconnect clears observed activity and readiness, reconnect resubscribes, and restart acquires a new stream
baseline rather than retaining a stale lock. No authoring request is replayed. The server still rejects race losers Busy.

## Intended design: a ZIO RPC service

**Proposed, not implemented:** turn the browser RPC client into an application-scoped `YallmoRpcClient` ZIO service, not a wrapper around its current Futures.
The service owns one WebSocket connection, correlates requests with replies, and broadcasts typed notifications to independent consumers.
`MessageRepository` uses it directly to receive confirmed messages and fetch cache misses; other application services use the same connection.
Browser callbacks stay inside a small transport adapter; ZIO manages waiting, errors, timeouts and cleanup, with any Future conversion kept at the UI edge.
Keep the existing wire protocol and reconnect policy, and never automatically replay mutations.

```text
                    Laminar UI
                        │
            ┌───────────┴────────────┐
            ▼                        ▼
   MessageRepository        Other application services
     • cache by ID                   │
     • fetch on miss                 │
            │                        │
            └───────────┬────────────┘
                        ▼
               YallmoRpcClient
                 ZIO service
          requests ↔ replies / notifications
                        │
                        ▼
            Browser WebSocket adapter
                        │
                        ▼
                      Server
```
