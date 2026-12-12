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
