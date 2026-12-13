# Architecture and conversation flows

## Structure and ownership

```text
Yallmo build
  └─ fabiopinheiroPortfolio (fabiopinheiro-portfolio/)
       ├─ protocolJS → modelJS (shared domain types and codecs)
       └─ Scala.js + Laminar → linked ES module → Vite

Browser → Vite :5173 (page / linked JavaScript + same-origin routes)
       ├─ /auth/* → HTTPS proxy → https://yallmo.fabiopinheiro.com/auth/*
       └─ /rpc    → WS proxy   → wss://yallmo.fabiopinheiro.com/rpc
                       └─ authenticated stored sessions/messages
```

No separate website server exists. Existing Yallmo server and Docker bundling remain unchanged. The browser uses same-origin routes. Vite validates original HTTP/WS origins before forwarding to the fixed remote domain and normalizing the upstream Origin; HTTPS certificate checks stay enabled. There is no old localhost backend fallback. The Node HTTPS agent honors operator egress proxy settings; it cannot grant blocked-domain access. Production must expose equivalent same-origin routes. The build remains similar to `web-harness`, without depending on its application implementation or the separate generic RPC framework.

Scala sources stay in `fmgp.yallmo.fabiopinheiro.web`:

| Module | Interface / responsibility |
| --- | --- |
| `App` | Mounts the chat inside the agent-first page shell. Owns composer, ordered history, status and lifecycle; retains confirmed session state, guards sends, reads/writes the session URL fragment, and starts an exchange on explicit Send or restore. |
| `PortfolioPage` | Static profile/page shell and the empty-history welcome with suggested questions. Receives the existing chat element and a draft-selection callback; suggestions only fill/focus the composer. Has no backend, raw evidence-file or authentication dependency. |
| `PortfolioConversation` | `open(): Future[Unit]`, `isConnected`, `restore(): Future[SavedConversation]`, `submit(prompt, previousState): Future[SavedConversation]`, `close(): Unit`, and a disconnect callback. Owns one validated live socket per mount/reconnect, serialized RPC, deadlines and cleanup. Successful turns retain the socket. |
| `PortfolioBackend` | Fixed upstream domain for display; same-origin auth paths and page-host WS/WSS RPC URL. No browser-supplied upstream target or localhost backend fallback. |
| `SavedConversation` | Complete confirmed transcript at a captured `SessionState` head, plus an optional terminal execution failure. It is not an optimistic transcript. |
| `vite/` | HTML/bootstrap, CSS/layout, npm lockfile and synthetic Playwright checks. Serves assets and guarded fixed-domain auth/RPC proxies; includes focused Node proxy checks. |

`EchoProbe` was removed. Its independent `agents.invoke` flow cannot supply conversation history merely by linking message parents; session-aware `turn.submit` is used instead.

## Agent-first draft boundary

The visual draft is a conversational portfolio, not a long CV page with secondary chat. `PortfolioPage.render(chat)` wraps the existing chat; `PortfolioPage.welcome(enabled)(select)` is shown only while history is empty. The subtitle is “Fábio Pinheiro · Conversational portfolio” and the footer identifies the chat as an AI assistant about Fábio's work. User-requested cleanup removed public draft/preview/development labels, not the AI disclosure or connection gate. Experience themes and question wording are curated static text, not a browser import of the evidence bank. A dedicated `portfolio` ChatGPTAgent is configured server-side with `gpt-6.1-sol`, a curated factual prompt and only the skill-reading tool group/functions. Its allowed knowledge is `fabiopinheiro-portfolio-experiences`, `scala-developer` and `yallmo-guide`; no execution tools or filesystem are added. Skills inform answers and useful follow-up questions, not file dumps or lookup narration. Skills are not secret; displaying their implementation is outside the portfolio goal. Yallmo is the user-confirmed latest public project and this assistant's backend. Remote activation and visitor permissions remain separate work. The keyboard skip link focuses Message, or the connection action when Message is disabled, without changing the saved-session fragment. See [layout](layout.md) for the visible design and responsive behavior.

## Experience knowledge ownership

The [experience skill](../fabiopinheiro-portfolio-experiences/SKILL.md) owns the [project index](../fabiopinheiro-portfolio-experiences/README.md), template and 15 draft project/engagement entries. Its files live directly under organisation or `Personal/` directories; they are no longer nested under this website-development skill. The move preserves the source text and does not approve it for publication. The browser does not import these files. The subsequent `agents.portfolio` configuration grants this experience skill plus Scala/Yallmo references, not the website-development skill. Yallmo's startup snapshot must be refreshed by a restart/redeployment to discover the new skill and drop the old `experiences/*` section paths; agent/config snapshots also require activation. Budget: 10 model turns, 8 actions, 120 seconds, sequential calls.

## Visitor-facing history

`App.accept` retains the complete saved `SessionState` head, but projects only `user` and non-Commentary `assistant` messages into chat entries. `tool_call`, `tool_result`, `context`, `reasoning`, `system` and assistant Commentary remain stored background context; they do not become visitor bubbles on send or reload. Assistant messages without a phase remain visible for compatibility. This is presentation filtering, not server authorization or transcript deletion. Plain-text Laminar rendering and stable message IDs remain.

## Session identity and startup

- A fresh page generates a unique `portfolio-<uuid>` name locally. Mount authenticates/checks the live connection automatically, but creates **no conversation or message** until Send. Input and suggestions are locked until the authenticated RPC handshake succeeds.
- Before first submission, put `#conversation=<session-id>` in the URL via history replacement. This makes the initial session discoverable even if its terminal reply is lost.
- When opening/reloading a conversation URL, validate its `SessionId` then restore it. Do not send a prompt or allocate another session.
- A valid but missing session, malformed URL, failed read or transport error does not silently start a new conversation. Sending remains paused. If the first request never created a session, remove the URL fragment to start fresh after fixing the error.
- The URL holds only an identifier, not credentials or message contents. It is a navigation/reference choice, not authorization or privacy isolation. No session list, switching controls or automatic cross-tab synchronization are implemented.

## Authentication and live readiness

```text
Mount or explicit Retry connection (input locked)
  → GET /auth/session (same-origin credentials; fixed-domain Vite proxy in development)
  → portfolio account already active: reuse its HttpOnly cookie
  → absent/different account: POST /auth/login
       JSON { username: "fabiopinheiro_portfolio", password: "nopassword" }
       Content-Type: application/json, X-Yallmo-CSRF: 1
       require successful response identifying fabiopinheiro_portfolio
  → open same-origin /rpc (WS locally, WSS on HTTPS) with browser-managed cookie
  → initialize { clientName: "fabiopinheiro-portfolio" }
  → require portfolio identity and website actor, a defaultAgentId present in configuredAgentIds,
       advertised turn.submit, sessions.state, messages.ancestors and messages.read
```

A successful HTTP request or browser online flag alone is not readiness: the socket must be open and the initialized identity, actor, per-user default recipient and required methods validated. The optional protocol `defaultAgentId` is required by this website: absent, unknown or unadvertised defaults keep the composer locked; no Echo/first-agent fallback is used. The connection is kept open between turns; close/error/offline immediately locks the composer. The initial connect deadline is 15 seconds. Retry is explicit, never a polling/replay loop.

The repository backend enforces same-origin requests, no CORS and SameSite=Strict cookies. The development proxy preserves those protections: exact original Origin checks precede HTTP and WS proxy admission, then upstream Host/Origin target the fixed HTTPS domain. No cookie flags or TLS verification are weakened. Domain access may require sandbox approval; the user reports connectivity now works. No new live skill-backed inference or remote restart was performed.

A 401 from the initial cookie probe is expected before first login; other session-check failures do not force a new login. Reusing the cookie avoids repeated password derivation, cookie revocation and server login rate limiting during rapid sends/reloads. RPC `initialize` is a handshake, not password authentication; no claimed `userId` is supplied.

The public demo account is an operator, **not portfolio-only authorization**. Cookies are shared by host rather than port and login may replace the harness account on that host. Closing the socket does not log the account out. These restrictions are in the main skill; there is no new backend permission policy here.

## First send and continued turns

```text
Explicit Send (nonblank; no concurrent send/restore)
  → show pending text as "You (unconfirmed)"; retain any next draft
  → require the existing validated live connection
  → turn.submit {
       target: New(name = URL session ID) on first Send,
               Existing(sessionId) on subsequent Sends,
       agentId: initialize.defaultAgentId for the authenticated portfolio user,
       task: { prompt: submitted text },
       actingAgentId: server-returned owned website actor,
       expectedHead: last confirmed saved head for Existing,
       resetContinuation: false
     }
  → await terminal TurnOutcome (expand events.read continuation when supplied)
  → require result session ID to match the selected URL session
  → load actual saved ancestry and bodies from the returned head
  → replace pending entry with confirmed transcript; preserve existing nodes by message ID
  → keep returned session/head and live socket for next Send
```

`turn.submit` creates/advances a managed session and builds the agent request from stored ancestry. The browser does not author independent root Message envelopes or assemble model context from UI strings. Normal chain: first user root → reply → second user (parent is prior reply) → next reply. `expectedHead` prevents a stale page from appending as though it had seen another writer's changes.
The browser never contains a recipient name or model choice. It submits to the authenticated connection's validated `defaultAgentId`; changing that backend user setting and restarting/reconnecting changes recipient without rebuilding the site. `yallmo.yaml` currently maps `users.fabiopinheiro_portfolio.defaultAgentId` to `agents.portfolio` (`ChatGPTAgent`, `sbx-openai`, `gpt-6.1-sol`, low thinking). Explicit empty tools/functions/skills prevent inherited capabilities; no filesystem is configured. The agent uses a conservative curated prompt, not raw skill Markdown or a retrieval pipeline. Its budget is two turns, one action, 120 seconds; the browser's separate 30-second local wait does not cancel server work. Server runtime/config snapshots require restart; no live remote provider invocation was tested. Zero agent tools does not remove the account's operator-level RPC permissions.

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

- One 15-second deadline covers connection/auth/initialization; each send/restore has a separate 30-second deadline covering terminal response and history hydration. This is a local wait limit, **not server cancellation**.
- At most one send/restore is active in the page. A stale-head conflict or Busy rejection is not retried. Other tabs can write the same shared URL session; reload reconciles the observed transcript before another explicit send.
- Transport/protocol/history failures lock input/Send/suggestions. The composer action becomes Retry connection. An explicit reconnect reopens/authenticates and reads any selected conversation before unlocking; reload is also supported. Visible prior confirmed history, pending/unconfirmed text and next draft remain on the current page; unsent draft text itself is not persisted across refresh.
- Lost terminal responses can leave server work running or saved. Reload only reads the referenced session; it never replays the original prompt. If work is still running, a later explicit send may get Busy/Conflict and pause again; there is no durable run recovery UI.
- Session not found is not automatically converted to New. No generic retry, idempotency, rollback, undo or implicit fork is promised.
- Strict version/ID/result-error envelope checks and shared codecs validate RPC replies. One response is pending at a time; no unsolicited notification stream is created. Incoming JSON frames are limited before parsing to 1 Mi UTF-16 code units (native allocation already happened).
- Operation success clears its deadline but retains the socket. Failure/timeout/unmount clears deadlines, aborts fetch, fails pending waits, detaches handlers and closes the socket. Offline listeners are registered/removed with mount/unmount. Connection-generation guards ignore retired callbacks. Late login responses cannot start an exchange after retirement. The cookie remains valid until server expiry/replacement/logout.
- Native form/label/button semantics remain. Offline input is disabled with the exact placeholder `Backend https://yallmo.fabiopinheiro.com not connected.`; the same composer button becomes `Retry connection` instead of `Send`. No visible verbose fetch/CORS error block or redundant disconnected status line is rendered. A concise visually hidden live description preserves accessibility. Drafts remain in memory. Modern Web Guidance informed the native disabled state, helper description and announcements.

## Build and extraction

Development: `fabiopinheiroPortfolio/fastLinkJS` → `target/scalajs-dev/main.js` → Vite 5173. The configured remote backend domain and compatible browser origin/cookie policy are needed for live chat; a local 8080 server is no longer used. Tests own loopback Vite 5189 and mock auth/RPC; they do not depend on live storage/provider access.

Asset bundle: `fabiopinheiroPortfolio/bundleFrontend` → `fullLinkJS` → `target/scalajs-prod/main.js` → Vite `dist`. This is not a self-contained authenticated deployment or a server JAR.

Extraction still requires the module, this skill, build/plugin/formatter settings and ignore rules **plus a deliberate plan for the shared `protocolJS`/`modelJS` artifacts and the authenticated Yallmo backend**. The new dependency is real stored sessions, not merely a standalone static preview. No backend storage/private config/provider credentials should be copied into the frontend.
