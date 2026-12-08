# Architecture and conversation flows

## Structure and ownership

```text
Yallmo build
  └─ fabiopinheiroPortfolio (fabiopinheiro-portfolio/)
       ├─ protocolJS → modelJS (shared domain types and codecs)
       └─ Scala.js + Laminar → linked ES module → Vite

Browser → Vite :5173
            ├─ page / linked JavaScript
            ├─ /auth/* HTTP proxy → existing Yallmo server :8080
            └─ /rpc WebSocket proxy → existing Yallmo server :8080
                                          └─ stored conversation sessions/messages
```

No separate website server exists. Existing Yallmo server and Docker bundling remain unchanged. Vite preserves Host/Origin on proxies; it and the backend currently share a network namespace. The build remains similar to `web-harness`, without depending on its application implementation or the separate generic RPC framework.

Scala sources stay in `fmgp.yallmo.fabiopinheiro.web`:

| Module | Interface / responsibility |
| --- | --- |
| `App` | Mounts the chat, composer, ordered history and status. Retains confirmed session state, guards sends, reads/writes the session URL fragment, and starts an exchange on explicit Send or restore. |
| `PortfolioConversation` | `restore(): Future[SavedConversation]`, `submit(prompt, previousState): Future[SavedConversation]`, `close(): Unit`. Hides cookie authentication, socket/RPC handling, turn submission, ancestry paging, content hydration and cleanup. One instance per exchange. |
| `SavedConversation` | Complete confirmed transcript at a captured `SessionState` head, plus an optional terminal execution failure. It is not an optimistic transcript. |
| `vite/` | HTML/bootstrap, CSS/layout, npm lockfile, proxy configuration and synthetic Playwright checks. |

`EchoProbe` was removed. Its independent `agents.invoke` flow cannot supply conversation history merely by linking message parents; session-aware `turn.submit` is used instead.

## Session identity and startup

- A fresh page without a fragment generates a unique `portfolio-<uuid>` session name locally but creates **nothing** on the backend until Send.
- Before first submission, put `#conversation=<session-id>` in the URL via history replacement. This makes the initial session discoverable even if its terminal reply is lost.
- When opening/reloading a conversation URL, validate its `SessionId` then restore it. Do not send a prompt or allocate another session.
- A valid but missing session, malformed URL, failed read or transport error does not silently start a new conversation. Sending remains paused. If the first request never created a session, remove the URL fragment to start fresh after fixing the error.
- The URL holds only an identifier, not credentials or message contents. It is a navigation/reference choice, not authorization or privacy isolation. No session list, switching controls or automatic cross-tab synchronization are implemented.

## Authentication per exchange

```text
GET /auth/session (same-origin credentials)
  → portfolio account already active: reuse its HttpOnly cookie
  → absent/different account: POST /auth/login
       JSON { username: "fabiopinheiro_portfolio", password: "nopassword" }
       Content-Type: application/json, X-Yallmo-CSRF: 1
       require successful response identifying fabiopinheiro_portfolio
  → open ws(s)://<page host>/rpc with browser cookie
  → initialize { clientName: "fabiopinheiro-portfolio" }
  → require portfolio identity and website actor, configured Echo,
       advertised turn.submit, sessions.state, messages.ancestors and messages.read
```

A 401 from the initial cookie probe is expected before first login; other session-check failures do not force a new login. Reusing the cookie avoids repeated password derivation, cookie revocation and server login rate limiting during rapid sends/reloads. RPC `initialize` is a handshake, not password authentication; no claimed `userId` is supplied.

The public demo account is an operator, **not Echo-only authorization**. Cookies are shared by host rather than port and login may replace the harness account on that host. Closing the socket does not log the account out. These restrictions are in the main skill; there is no new backend permission policy here.

## First send and continued turns

```text
Explicit Send (nonblank; no concurrent send/restore)
  → show pending text as "You (unconfirmed)"; retain any next draft
  → authenticate and initialize
  → turn.submit {
       target: New(name = URL session ID) on first Send,
               Existing(sessionId) on subsequent Sends,
       agentId: Echo,
       task: { prompt: submitted text },
       actingAgentId: server-returned owned website actor,
       expectedHead: last confirmed saved head for Existing,
       resetContinuation: false
     }
  → await terminal TurnOutcome (expand events.read continuation when supplied)
  → require result session ID to match the selected URL session
  → load actual saved ancestry and bodies from the returned head
  → replace pending entry with confirmed transcript; preserve existing nodes by message ID
  → keep returned session/head for next Send; close exchange
```

`turn.submit` creates/advances a managed session and builds the agent request from stored ancestry. The browser does not author independent root Message envelopes or assemble model context from UI strings. Normal chain: first user root → reply → second user (parent is prior reply) → next reply. `expectedHead` prevents a stale page from appending as though it had seen another writer's changes.
Only the existing Echo agent is selected. It is provider-free and still answers `ECHO: <latest user text>`; its response format does not demonstrate that a model recalled prior turns. Parent linkage and actual session history are independently checked in validation.

Successful `TurnOutcome` gives confirmed session state. A failed outcome with a session still loads its saved messages, retains that session and displays the failure; accepted input is not rolled back. No result session means a failure, never permission to fabricate a new root.

## Restore and history reads

On URL load: `sessions.state(sessionId)` captures the head and count. After a terminal turn: use the returned state directly. Then:

1. `messages.ancestors` walks backward from that **immutable captured head**, collecting pages in transcript order. Validate nonempty pages, distinct IDs, requested head, adjacent parents, continuation parent and absence of cycles/overlap. There is a 10,000-message client safety ceiling, reported as an error rather than silent truncation.
2. Require the complete ancestry count to match the captured session count.
3. For each header without content, use `messages.read(id, offset)` until EOF. Check unchanged header/total, exact UTF-16 offsets, progress and chunk bounds. Only fully assembled content becomes visible as confirmed text. Each body is limited to 32 Mi UTF-16 code units.
4. Return `SavedConversation`; never mix a newly moving session pointer into a partial history read.

Large terminal outcomes may be `RpcContinuation` references. Read `events.read` chunks and validate offsets/totals/progress before decoding the full `TurnOutcome`; do not assume every successful RPC reply contains a terminal outcome inline.
No live event subscription, polling, `sessions.get`, client history cache or provider continuation inspection is needed for this simple send/restore flow. All public saved snapshot roles are retained; opaque provider data does not enter the UI.

## Failure, concurrency and lifetime

- One 30-second overall deadline covers authentication, socket initialization, terminal response and history hydration. This is a local wait limit, **not server cancellation**.
- At most one send/restore is active in the page. A stale-head conflict or Busy rejection is not retried. Other tabs can write the same shared URL session; reload reconciles the observed transcript before another explicit send.
- Transport/protocol/history failures pause Send until a reload. Visible prior confirmed history, pending/unconfirmed text and next draft remain on the current page; unsent draft text itself is not persisted across refresh.
- Lost terminal responses can leave server work running or saved. Reload only reads the referenced session; it never replays the original prompt. If work is still running, a later explicit send may get Busy/Conflict and pause again; there is no durable run recovery UI.
- Session not found is not automatically converted to New. No generic retry, idempotency, rollback, undo or implicit fork is promised.
- Strict version/ID/result-error envelope checks and shared codecs validate RPC replies. One response is pending at a time; no unsolicited notification stream is created. Incoming JSON frames are limited before parsing to 1 Mi UTF-16 code units (native allocation already happened).
- Success/failure/timeout/unmount clears the deadline, aborts fetch, fails pending waits, detaches handlers and closes the socket. Late login responses cannot start an exchange after retirement. The cookie remains valid until server expiry/replacement/logout.
- Native form/label/button semantics remain; no custom Enter shortcut, HTML/Markdown injection, focus jump or added navigation control. Current styling is unchanged. Modern Web Guidance informed retaining the form semantics and disabled-while-pending submit behavior.

## Build and extraction

Development: `fabiopinheiroPortfolio/fastLinkJS` → `target/scalajs-dev/main.js` → Vite 5173. The backend on 8080 is needed for real conversation storage. Tests own loopback Vite 5189 and mock auth/RPC; they do not depend on live storage/provider access.

Asset bundle: `fabiopinheiroPortfolio/bundleFrontend` → `fullLinkJS` → `target/scalajs-prod/main.js` → Vite `dist`. This is not a self-contained authenticated deployment or a server JAR.

Extraction still requires the module, this skill, build/plugin/formatter settings and ignore rules **plus a deliberate plan for the shared `protocolJS`/`modelJS` artifacts and the authenticated Yallmo backend**. The new dependency is real stored sessions, not merely a standalone static preview. No backend storage/private config/provider credentials should be copied into the frontend.
