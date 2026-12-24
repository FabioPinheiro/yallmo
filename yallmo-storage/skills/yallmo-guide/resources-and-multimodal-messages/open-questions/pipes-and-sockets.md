# Pipes and sockets as live resources

**Future capability, not implemented.** The intention is to work in terms of `ResourceId.Pipe` and `ResourceId.Socket`, not Bash commands, Linux file descriptors or socket addresses. No IPC implementation or transport selection is requested now.

## Goal

An incoming stream can be shared with another running agent. A Scalamode invocation can accept a pipe as input and process its bytes without the caller's model reading them. The agent can discuss the same stream before, during and after processing. Reopening the conversation must not reconnect, consume bytes or restart execution.

```text
Incoming socket S ── authorized read ──► agent B's tool
Producer ──► pipe P ──► Scalamode ──► result R
```

The caller passes an ID and requests an operation. The stream owner would check permissions and supply a bounded reader or writer to the authorized invocation. No live object, credentials or operating-system handle belongs in the message. An ID is not a bearer token. A minimal `ResourceService` that discards annotations must not affect the lifetime of the actual stream.

A `Reference(id)` must never start consuming a stream. Whether a live source can be attached to a model request at all is open. An unbounded or unsupported source should be treated as [unavailable for attachment](unavailable-attachments.md), not read indefinitely or automatically recorded.

## What does sharing mean?

| Option | Benefit | Cost |
| --- | --- | --- |
| Transfer the reader | Simple, no duplicate processing. | The original consumer loses access; define the handoff point. |
| Competing readers | Useful for distributing independent work. | Readers divide the input. They do not each receive a copy; byte streams may split records. |
| Broadcast from now on | Multiple observers can see the same future data. | Slow consumers require bounded buffering, backpressure, dropping or disconnection. |
| Record a bounded interval as a Blob | Replayable, independently readable, suitable for a later model request. | Extra storage, latency and retention decisions. Not the live stream. |

## Questions for later

- Does a socket ID name a listener, one accepted connection or one direction of that connection? Closing and reopening the same port must not silently retarget an existing connection ID.
- Can the receiving agent read, write, forward or close it? Who owns cancellation, timeouts, EOF, cleanup and expiry when an agent or Scalamode exits?
- What byte, time and queue limits apply? What happens on a partial read or a failed consumer? A stream is not necessarily seekable or replayable.
- Can one tool take multiple named inputs or produce a live output? Should a tool see a byte stream, framed records or both?
- Local pipes and SSH exec channels could support binary stdin/stdout with stderr separate. Does a remote workspace need other transports? Crossing a machine boundary needs explicit permission. Do not retry a consumed stream automatically.

**First decision when revisited:** when agent A shares an incoming stream with B, should A still receive every byte? The answer changes the behavior more than the choice of transport.
