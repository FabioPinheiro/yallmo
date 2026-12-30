# Yallmo RPC methods and web-page usage

This is an implementation inventory of the Yallmo JSON-RPC protocol on `/rpc`, not a proposal for a new API. It covers every method name declared in `YallmoProtocol`, including server notifications and disabled definitions. It does not cover the separate generic RPC framework or Scalamode tool functions.

Read this alongside [the wire protocol](../../../server/PROTOCOL.md), [the glossary](yallmo-guide.md), and [the web-page layout draft](web-harness-site-map-and-layout.md). The source of truth for availability is the server dispatcher and the capabilities returned by `initialize`, not the existence of a Scala protocol definition or client adapter.

## Reading the tables

- **Viewer**: available after initialization to both viewers and operators, subject to transport authentication policy. It does not imply anonymous public access.
- **Operator**: requires an initialized operator identity. Execution requests also validate ownership of the supplied acting agent.
- **Administrator + restart support**: authenticated principal whose effective configured user has `admin: true` (default `false`), plus automatic Linux exact `yallmo-dev.service` user-unit cgroup detection. Claimed IDs and client flags never grant admin; unsupported runs start normally without restart.
- **Operator + audio**: advertised only when streaming transcribers are configured; engine readiness is checked when starting a recording.
- **Notification**: server-to-client message, not a request a page calls.
- **Disabled**: declared in the protocol, but not dispatched or advertised by the current server.
- **Snapshot**: the shared public `MessageSnapshot`; omitted content means header-only, while present content is always complete (including an empty string). Headers include `loadedSkills`: the sorted skill/section references introduced by that message, not skill contents or an accumulated session-wide list. Snapshots exclude opaque provider continuation data. `agents.invoke` instead exchanges payload-flexible `Message` values.

All implemented requests except `initialize` require an initialized connection. `initialize` returns the methods and notifications enabled for that connection. A page must not infer capability from a configured agent's mere presence.

`users.<name>.defaultAgentId` in `yallmo.yaml` optionally supplies the connected user's initial assistant recipient.
`users.<name>.admin` optionally grants restart authority (default `false`). `initialize.identity.admin` is backend-derived;
the UI must also require advertised `server.restart`, since admin does not establish host support. Viewer/Operator meanings
and other method discovery are unchanged.

## Complete method inventory

### Implemented client-to-server requests

| Method | Access | Principal parameters | Result / behavior | Purpose |
| --- | --- | --- | --- | --- |
| `initialize` | Connection handshake | `clientName`, optional `userId` | Server instance, identity/owned actors, enabled methods/notifications, configured agent IDs, optional per-user `defaultAgentId`, blob chunk limit, streaming transcriber settings | Establish identity and capabilities; does not execute an agent. The transport principal takes precedence over a claimed local user. |
| `sessions.list` | Viewer | Empty | All `SessionSummary` values | Discover conversations without sending transcripts, message IDs, or heads. No pagination or temporal filter. |
| `sessions.state` | Viewer | `sessionId` | `SessionState`: metadata, participants, message count, head, optional `toolRecovery` | Inspect one session's current publication without putting its transcript on the wire. |
| `sessions.get` | Viewer | `sessionId` | `SessionSnapshot`; large histories are replaced by `historyHead` for ancestry paging | Explicitly load one session's saved headers; JVM selected-history helpers additionally hydrate public bodies for terminal rendering. |
| `sessions.archive` | Operator | `sessionId`, `expectedRevision`, `archived` (boolean) | Updated `SessionState` | Revision-checked archive/unarchive using durable `meta.archivedAt`; preserves history, info, participants and execution. |
| `sessions.rename` | Operator | `sessionId`, `expectedRevision`, required `title` (string or null) | Updated `SessionState` | Set/reset a display title with revision checking; preserve session ID, lineage, and other info. |
| `sessions.create` | Operator | Required `name: SessionId`, `head: MessageId`; optional `title: String` | New `SessionState` at the stored message's ancestry | Create a session without inference, copying messages, or changing existing sessions. `name` is its session ID, not a display title; the optional trimmed, nonblank single-line title (max 256 characters) is stored during creation; omission keeps `fork-<headMessageId>`. The server derives the initial participant from the authenticated user's website actor. |
| `sessions.moveHead` | Operator | `sessionId`, required `expectedHead: MessageId or null`, `head: MessageId`, optional `confirmRecovery: Boolean` | Updated `SessionState`; atomically checked pointer replacement | Move an existing session to validated, already stored ancestry only if its current head matches the captured guard. Preserve messages, participants and descriptive metadata; never execute an agent. |
| `messages.list` | Viewer | Empty | All stored `MessageSnapshot` headers | Inspect persisted messages, including branches outside current session histories. Single unpaged result. |
| `messages.read` | Viewer | `id`, optional UTF-16 `offset` | Exact header plus bounded public-content fragment, total and EOF | Direct ID lookup; clients assemble all chunks before caching complete `Some(content)`. |
| `events.read` | Viewer | Connection-owned `token`, optional UTF-16 `offset` | Bounded JSON text fragment, total and EOF | Read fixed header pages, complete referenced live deltas or completed terminal-result continuations; never execute/replay. |
| `messages.ancestors` | Viewer | `head`, optional `stopBefore`, `maxMessages`, `maxBytes` | Bounded transcript-order snapshots plus `next` parent ID | Traverse immutable ancestry from a captured head, independently of later session-head changes. |
| `agents.list` | Viewer | Empty | Registered agent IDs plus actors belonging to connected users | Inspect runtime registry/presence; not a list of historical message authors or solely configured recipients. |
| `tools.list` | Viewer | `agentId` | Effective tool groups and their callable function definitions | Inspect one configured agent's resolved tools without inference or function invocation. |
| `skills.list` | Viewer | Empty | All skill summaries and catalog diagnostics | Discover the startup skill catalog, not every skill document's contents. |
| `skills.read` | Viewer | `name`, optional `section` | Selected skill/document content, summary, available section paths, metadata | Read one skill's instructions or one catalog document on demand. |
| `agents.skills` | Viewer | `agentId` | Effective skill summaries and `modelDiscoveryAvailable` | Inspect which skills one configured agent can access and whether automatic model discovery is available. |
| `agents.instructions` | Viewer | `agentId` (strict) | Complete final provider-neutral `instructions` plus separate effective grouped tool schemas | On-demand configured/default-workspace preview including guidelines and effective skill advertisement/guidance; account tool policy applies. No inference, history writes or function execution. Excludes conversation-specific and provider-internal instructions; not included in agent summaries. |
| `skills.availability` | Viewer | Skill `name` | Per-agent availability and sanitized errors | Explain access to one skill across configured agents. Availability does not mean loaded into a conversation. |
| `blobs.list` | Viewer | Empty | All stored blob IDs | Discover attachments without sending their bytes. No pagination. |
| `blobs.read` | Viewer | `blobId`, `offset`, `maxBytes` | Base64 chunk, total byte count, offset, `eof` | Download one attachment through bounded responses. The client assembles the complete download. |
| `blobs.upload` | Operator | `begin(blobId,totalBytes)`, `append(blobId,offset,dataBase64)`, `complete(blobId)`, or `abort(blobId)` | Begun/appended/completed/aborted acknowledgement | Stage a connection-owned binary upload in bounded commands. No automatic replay/resume guarantee. |
| `sessions.activity` | Viewer | Optional subscription `scope` | Stream identity and revisioned running-session set | Read-only admission snapshot and capability discovery; live clients opt into activity in event subscriptions. |
| `events.subscribe` | Viewer | Optional `activity: true`, `nonce`, `scope`: `all`, `inventory`, or `session` + `sessionId` | Subscription identity, stream/start sequence, initial messages/sessions/pending overlay, optional fixed-membership `next` page token | Register before reading the baseline so live changes can be reconciled with initial state. Scope controls the baseline and subsequent updates; details below. |
| `events.subscriptions` | Viewer | Empty | Descriptors of active subscriptions on the calling connection | Diagnose scope/identity without reading history, consuming updates, or changing subscriptions. No current web-page caller. |
| `events.unsubscribe` | Viewer | `subscriptionId` | Empty | Release one connection-owned feed without closing other feeds. |
| `turn.submit` | Operator | New/existing `target`, recipient `agentId`, `task`, owned `actingAgentId`, optional `expectedHead`, `resetContinuation`, `recoveryId`, `clientCapabilities` | Terminal `TurnOutcome`: session state/result or acceptance/failure; no full transcript | Submit a user task to session-aware agent execution. New sessions are created as part of submission, not by opening a page. A first or changed `clientCapabilities` snapshot is saved as rendering guidance before the prompt; omission retains guidance from the selected conversation ancestry. |
| `turn.generate` | Operator | `source`, `mode`, `expectedHead`, selected `agentId`, owned `actingAgentId`, optional `recoveryId` | Terminal `GenerationOutcome`, including the actual destination even on known failure | Continue checks the observed head and calls core `generate(session, execution)` in place. Regenerate ignores the observed-head condition, selects the historical prompt with `GenerationContext.forAnswer`, explicitly forks there and generates in the new session. Admission rejects overlapping source/target work; retry stays in the same session and is not a fork. The core method takes no mode or expected head and never creates sessions. |
| `turn.recover` | Operator | `recoveryId` | `running`, `succeeded`, `failed`, or `unknown` | Read bounded, process-local, user-scoped status after disconnect. Not idempotency, transcript recovery, or permission to replay a turn. |
| `branches.submit` | Operator | `parentId`, recipient `agentId`, prompt `task`, owned `actingAgentId` | Terminal `BranchOutcome`, including newly saved message snapshots | Execute from immutable ancestry without creating, joining, or advancing a session. Saved branches remain visible in the global graph. |
| `agents.invoke` | Operator | Recipient `agentId`, input `Message`, owned `actingAgentId`, optional `scalamodeExecution` | One saved response `Message` parented to the saved input | Independent single-message invocation, not the managed agent/tool loop. No inherited session history; a supplied parent is validated but does not load a conversation for inference. |
| `speech.synthesize` | Operator | `voiceId`, literal bounded `text` | Complete WAV in `wavBase64`; no storage or session lookup | Ephemeral manual Read. Advertised voice keys only; 512 KiB decoded WAV cap, typed oversized-audio error `-32020`, bounded concurrency/timeouts. |
| `server.restart` | Administrator + restart support | Strictly empty `{}` | `accepted: true` means fixed systemd restart job submitted, not completed; process-wide cached submission, never replay after uncertain replies | Rebuild frontend and restart `yallmo-dev.service`; not advertised to trusted-local claimed identities or ordinary hosts. |
| `scalamode.capabilities` | Operator | Empty | `jsNodeAvailable`, explanatory `reason` | Discover availability of the manual JS/Node Scalamode backend. Separate from agent registry inspection. |
| `providers.list` | Operator | Empty | Configured provider summaries and credential-presence status | Inspect provider configuration without exposing credentials/endpoints. Credential presence is not proof of validity or readiness. |
| `providers.login.start` | Operator | `providerId` | Connection-owned `attemptId`, authorization URL, expiry | Start a supported provider login workflow. |
| `providers.login.complete` | Operator | `attemptId`, `redirectUrl` | `restartRequired` | Finish provider authorization and privately persist credentials. False means active for future runtime requests; true means restart is required. |
| `providers.login.cancel` | Operator | `attemptId` | Empty | Cancel the connection's pending provider-login attempt. |
| `diagnostics.request` | Operator | `sessionId` | Optional retained, redacted captured provider-request document | Explicitly inspect a previous request, not perform inference. Conversation/tool text remains sensitive. No current web-page caller. |
| `audio.start` | Operator + audio | Transcriber `agentId`, `nonce`, optional `language` | Recording ID and chunk/recording/duration limits | Admit a transient live-transcription workflow; does not create a conversation turn. |
| `audio.append` | Operator + audio | `recordingId`, `sequence`, PCM `dataBase64` | `nextSequence` | Feed ordered, bounded audio chunks to the admitted recording. |
| `audio.finish` | Operator + audio | `recordingId`, `finalSequence` | Empty; terminal transcription/storage outcome arrives through `audio.update` | Finish input and drain transcription. |
| `audio.cancel` | Operator + audio | `recordingId` | Empty | Cancel a transient recording; not a conversation rollback. |

### Implemented server-to-client notifications

| Method | Availability | Payload / behavior | Why clients receive it |
| --- | --- | --- | --- |
| `events.update` | Initialized event subscribers | Subscription/stream/nonce, ordered sequence, origin, and `pending`, `confirmed`, or `uncertain` change | Keep inventory, selected-session transcripts, and the graph current. Pending is an optimistic overlay, not proof of persistence; uncertain/gaps require a fresh baseline. |
| `audio.update` | Operator + configured audio workflow | Recording/nonce/sequence plus started, partial/final text, persisting, completed, cancelled, or failed update | Update live dictation incrementally and report its final transcript/storage outcome. |

### Declared but disabled definitions

These names complete the inventory; none is a working current web-page dependency. Requesting a disabled request method yields MethodNotFound after initialization. Disabled notification definitions are not emitted.

| Method | Declared shape | Intended purpose / current status |
| --- | --- | --- |
| `sessions.fork` | Legacy request: source session, optional target name and expected head; result `SessionState` | No active dispatcher branch. The current domain method is `fork(at: MessageId, target: SessionId)`: it shares complete stored ancestry, derives participants from historical authors, assigns fresh metadata and infers no source-session lineage. It has no source-head condition; retry stays in an existing session and is not a fork. The disabled request shape has not been migrated. |
| `runs.get` | Request by `runId`; run status and optional outcome | Future run registry/status draft; not the current terminal-response submission model. |
| `runs.cancel` | Request by `runId`; cancellation-request acknowledgement | Future run cancellation draft; not an available Stop/Undo API. |
| `commands.get` | Request by `commandId`; retained run reference/details | Future command lookup/deduplication draft; no active command ledger API. |
| `diagnostics.message` | Request by session/message IDs; snapshot plus optional provider request | Declared message diagnostic; only `diagnostics.request` is dispatched today. |
| `turn.started` | Notification with request/command/run/session IDs | Draft run-admission notification; not emitted by current turn submission. |
| `turn.progress` | Notification with run ID and sanitized display text | Draft transient run-progress notification; not emitted. Current live saved-message observations use `events.update`. |

## Methods used by each web page, and why

This section describes actual current call sites, not every adapter exposed by `OrchestratorWSClient`. “On demand” means a user action or selected detail, not every page mount. Common connection/title/attachment workflows are listed separately to avoid implying every page calls them on load.

### Fábio Pinheiro website (separately Vite-served)

The `fabiopinheiro-portfolio` chat uses HTTPS auth and WSS RPC at `yallmo.fabiopinheiro.com`. Mount checks `/auth/session`, logs in only when the portfolio cookie is absent/different, and validates a live initialized socket as the authenticated website actor before unlocking the composer. It requires the authenticated user's `defaultAgentId` to be present in `configuredAgentIds` and uses that recipient for every turn, with no hardcoded name or first-agent/Echo fallback. A successful turn retains the socket; close/error/offline locks messaging and the composer action becomes explicit Retry connection. The backend configures this user's default as a `gpt-6.1-sol` portfolio agent with only skill-reading functions for `fabiopinheiro-portfolio-experiences`, `scala-developer` and `yallmo-guide`; this is configuration, not an operator-account permission restriction. Browser auth/RPC stays same-origin through the guarded fixed-domain Vite development proxy. The page renders only user and non-Commentary assistant messages, not skill/tool results or other internal roles; saved history and its head remain complete for continuation. First Send uses `turn.submit` with New and a unique named session; later sends use Existing with the confirmed `expectedHead`, so the backend supplies saved conversation context instead of independent `agents.invoke` roots. The session reference lives in the URL fragment. Refresh reads `sessions.state`, then `messages.ancestors` and, for header-only bodies, `messages.read`. Terminal `turn.submit` continuations use `events.read` when needed. No event subscription or automatic authoring replay is performed; transport/protocol/read errors pause sending until history is reloaded. See the [website skill](../fabiopinheiro-portfolio/SKILL.md) for maintained flows, safety limits, credential/cookie implications and evidence.

The remaining tables describe the web harness, not this small client.

### Shared application connection and lifecycle

After the WebSocket handshake, the server sends a protocol-level Ping every 30 seconds to keep idle
proxy/port-forwarding paths alive. Browsers automatically reply with Pong; this requires no frontend timer,
JSON-RPC heartbeat method, or initialized event subscription. The connection-scoped sender shares the socket's
serialized writer, stops on disconnect, and shuts down the connection if a Ping send fails or takes over five
seconds (including writer contention). This is not a Pong watchdog and does not extend the eight-hour login
session or change the client's bounded reconnect/no-request-replay policy.

| Trigger / surface | Methods | Why |
| --- | --- | --- |
| Application mount or reconnect | `initialize` | Restore identity, owned acting agents, configured recipients, supported methods, audio settings, and transfer limits before allowing queries/actions. |
| Application capability configuration after connect | `scalamode.capabilities`, when advertised to an enabled operator | `App` configures the Scalamode model even if its page is not mounted; JS/Node backend discovery is therefore not exclusively a Scalamode-page mount call. |
| Leaving/refreshing/hiding a subscribed view or cancelling history assembly | `events.unsubscribe` | Release the prior feed. Reconnection/stream invalidation uses a new subscription/baseline, not durable replay or automatic authoring retries. |
| Controls & settings → Development → Rebuild & restart | Optional `server.restart` | Confirm once; pause normal connection recovery and submit a single restart. Read-only `/auth/session` polling waits for sign-in to become available, then reloads the document. No restart replay or build-log transport. |
| Explicit title save/reset in Chat or Graph | `sessions.rename` | Persist the display title using the observed metadata revision. |
| Chat and Graph selected-session tool checks, explicit title conflict/reload, or Graph head reconciliation | `sessions.state` | Read the latest metadata revision/title/head without requesting a transcript on the wire; current server still materializes history internally. A read retains the edit draft and never retries the mutation. |
| Attachment download from Chat, Graph, or Blobs | Repeated `blobs.read` | Retrieve the selected blob in chunks and assemble a browser download. Not an automatic download of all listed attachments. |
| Browser Read/Auto-read controls | None | Browser speech synthesis does not invoke a Yallmo agent, fetch history, or start a recording. |
| Manual Local Read / opted-in local Auto-read | `initialize.speech`, `speech.synthesize` | Operator-only ordered `tts` choices advertise opaque configuration-scoped `voiceId`, model and voice. The client prepares/segments visible text once; `{voiceId, text}` returns `{wavBase64}` directly with no message/session/blob lookup or persistence. Sequential lookahead (one request at a time; reserve 90 seconds against a three-minute pending cap excluding playback), no fallback, stale choices invalidated on reconnect. Local Auto-read requires fresh in-memory voice-scoped consent, never inherits browser consent and reads only new completed replies in the visible active Chat. A 512 KiB decoded WAV cap and per-batch wire budget keep replies below 1 MiB; typed error `-32020` permits finite splitting of only the unplayed segment. |
| Explicit saved narration | `agents.invoke`, `turn.submit`, `blobs.read` | A configured `TtsAgent` accepts literal `User(text)` in direct invocation, or only the final User/Assistant text in a session turn; earlier history is ignored for synthesis, not deleted. Persists accepted input, child `AudioAttachment` and complete WAV before output publication. Only direct invocation leaves session heads unchanged. Singular `providerId` and nonblank `config.voice` select one LocalTts provider independently of `tts`. |

### Page-specific calls

The web harness sends a complete `clientCapabilities` rendering snapshot with each new or existing `turn.submit`,
including replies to a selected Graph session. The Vite app advertises Markdown and fenced Mermaid diagrams only:
Markdown images become alt-text placeholders, blobs are downloads, and dictation and Read are not inline media renderers.
Continue and Regenerate (`turn.generate`) use saved history rather than sending a new snapshot.

| Page / route | Methods used | Trigger and reason | Data scope / caveat |
| --- | --- | --- | --- |
| Application-wide Chat/Graph activity | `events.subscribe` with `inventory`, `activity: true`; `events.update`; `events.unsubscribe` | One metadata-only subscription observes authoritative session admission even while Graph Live is paused or Chat unmounted. Support is discovered through `sessions.activity` in initialize methods. | Revisioned activity baseline plus start/release deltas, no transcripts or recovery tokens. Separate from local pending/recovery ownership; it gates only affected sessions and never triggers Auto-read or completion navigation. |
| Chat — `#/chat` | `events.subscribe` with `inventory`; `events.update`; `events.unsubscribe` | Mounted, visible, connected Chat owns a session-inventory feed to populate and update conversation navigation. | All summaries, not all transcripts. It does not use `sessions.list` for this current live inventory path. |
| Chat — `#/chat` | `events.subscribe` with `session`; `events.update`; conditional `events.read`; `events.unsubscribe` | Open/resume/reload the selected conversation and reconcile pending/confirmed publications. Opening a New draft can subscribe to its future ID before creation. | Selected canonical header ancestry, assembled before baseline readiness; bodies load only on expansion, and subscribing does not create a session. |
| Chat — `#/chat` | `turn.submit`; conditional `turn.recover` | Send a new/existing conversation task; after disconnect, look up an original submission carrying a recovery ID without resending the prompt. | Terminal results preserve AgentResult; oversized results use a fixed complete-result continuation assembled before publication. History is recovered through a fresh feed, not through recovery status. |
| Chat — `#/chat` | Cache-miss `messages.read`; shared title/attachment methods; dictation methods below | Expand a message card, edit a conversation title, download an attachment, or transcribe a microphone recording into a draft. | The application-owned `MessageRepository` caches only complete bodies; unopened cards do not fetch them. These are explicit actions, not prerequisites for every Chat load. |
| Conversation graph — `#/graph` | `events.subscribe` with `all`; `events.update`; conditional `events.read`; `events.unsubscribe` | Bootstrap the stored message graph and session pointers, maintain live pending/confirmed changes, refresh after invalidation, and stop the global feed when ineligible or Live is paused. | All persisted branches, including messages not on session heads. Fixed header pages include disconnected branches and render incrementally; body reads are not needed for graph startup. Search and Branches filtering operate locally over this inventory. |
| Conversation graph — `#/graph` | `events.subscribe` with `session`; `events.update`; conditional `events.read`; `events.unsubscribe` | Selecting a session activates the reused Chat selected-session feed for canonical history, replies and recovery. **Reload history** refreshes this feed. | One selected-session feed in addition to Graph's global feed and the application's metadata-only activity subscription, not another transcript inventory feed. Selecting a message or clearing selection retires the session feed. The global Live checkbox does not gate this separate canonical session feed. |
| Conversation graph — `#/graph` | `branches.submit` | **Send reply** from Message information submits from the explicitly selected confirmed message to the selected recipient agent. | Unnamed, sessionless execution; no existing session head is advanced. Branch output joins the graph. Unknown outcomes require explicit review rather than automatic resubmission; this request has no `turn.recover` recovery ID. |
| Conversation graph — `#/graph` | `turn.submit`; conditional `turn.recover` | **Send reply** from Session information continues the selected existing session through Chat's submission, draft and recovery machinery. | Advances that session, unlike a direct message reply. Reuses the canonical session feed and captured expected head; reconnect recovery reads the original turn's status without resending it. |
| Conversation graph — `#/graph` | `turn.generate`; conditional `turn.recover` | **Continue** or **Regenerate** appears left of **New Session** for eligible saved messages. Choose a source if several sessions qualify, then confirm the agent in the same dialog as Chat. | Uses the confirmed graph snapshot, even while Live is paused. The server validates the saved context. Graph follows the destination only if the original inspector is still mounted; recovery never resends generation. |
| Chat — `#/chat` | `sessions.create` | **Fork**, after Archive in the right panel, opens the shared title/creation dialog at the current saved head. | No inference, copied messages or changes to the source session/draft. Empty/loading/failed histories and active work cannot fork; acknowledged sessions join the list without switching away from the source. Unknown outcomes require explicit review before another creation. |
| Conversation graph — `#/graph` | `sessions.create` | **New Session**, beside **Children & Sessions**, opens a native confirmation dialog with editable default title and Cancel/Create Session actions. Confirming creates a session at the captured confirmed message. | A stable generated session ID and head are captured for the attempt. No inference and no changes to other sessions. The acknowledged state adds its marker/link even while global Live is paused; an uncertain result requires review. |
| Conversation graph — `#/graph` | `sessions.moveHead`; reconciliation `sessions.state` | Choose a stored target message in Session information and explicitly click **Update head**. **Reload current head** reads after conflict/uncertainty. | Compare-and-set using the captured current head, not a metadata/event revision. Preserve the target draft across reads, and require another explicit save after review. Locally acknowledged changes can update Graph while global Live is paused. |
| Conversation graph — `#/graph` | Shared title/attachment methods; cache-miss `messages.read` | Edit a selected session's title, download an attachment, inspect a confirmed message, or display the selected session head's message card. | Uses the application-owned `MessageRepository`; a miss fetches only the requested ID in bounded chunks, caching only a fully assembled body. Session head changes load the new head; late results for an old head do not replace the current card. Pending message details remain local observations. |
| Conversation graph — `#/graph` | None for local view operations or loaded-skills summaries | **Focus**, pan/zoom, sidebar resizing, Branches filtering, and loaded-skills rendering use existing graph/header state. | Both information views derive a sorted, deduplicated skill/section list from the selected message or session head's ancestry. This requires neither `skills.list`, `skills.read`, `agents.skills`, nor extra body reads. Changing the selected node can independently require a body read or selected-session subscription as described above. |
| Agents — `#/agents` | `agents.list`; on-demand `tools.list`, `agents.skills`, `agents.instructions` | Load/refresh runtime registry/presence; **Inspect: [Tools] [Skills] [Instructions]** independently reads effective capabilities or the complete prompt. The Instructions panel does not duplicate schemas shown in Tools. | Agent details are not eagerly fetched for every row. Presence-only/nonconfigured agents need not have an inspectable configured context. |
| Skills — `#/skills` and `#/skills/<name>?document=...` | `skills.list`; selected `skills.read`; on-demand `skills.availability`, `agents.skills` | Load catalog/diagnostics; open selected instructions/document; inspect the selected skill's availability; filter catalog by one agent's effective skills. | Search, discovery filtering, and the eight-item page control are client-side over the full catalog. Selected documents/availability are fetched on demand. Agent options come from shared configured-agent state. |
| Providers — `#/providers` | `providers.list`; `providers.login.start`, `providers.login.complete`, `providers.login.cancel` | Load/refresh provider summaries; start authorization, submit the redirect URL, or cancel the pending attempt. | Operator-only administrative workflow. The list exposes credential presence, not secrets or tested readiness; completion can require restart. |
| Blobs — `#/blobs` | `blobs.list`; on-demand repeated `blobs.read` | List stored blob IDs, then download only the chosen attachment. | All IDs are listed at once; blob content is not fetched just to display the list. |
| Scalamode — `#/scalamode` | `agents.invoke`; shared `scalamode.capabilities` discovery | Explicitly run a Scalamode ToolCall through a selected configured recipient, with a chosen execution environment. | Independent input/output messages, not a conversation turn or session subscription. Recipient options come from `initialize`/shared state, not a page-local `agents.list` request. |
| SDLC — `#/sdlc` | No page-specific Yallmo JSON-RPC | Read tasks/intents through the HTTP endpoints listed below. | Still lives in the application shell, whose shared connection can initialize independently. |
| Login gate | No Yallmo JSON-RPC | Restore/check the HTTP session, sign in, or sign out before mounting/unmounting the application. | The gate does not mount the WebSocket application before session restoration succeeds. |

### Graph workflow contracts

The shared information sidebar does not introduce inspector-specific RPC methods. Its two reply modes have different persistence effects:

| Selected object / action | RPC contract | Persistence effect |
| --- | --- | --- |
| Message — Send reply | `branches.submit` | Save an unnamed branch from that message; do not move a session. |
| Session — Send reply | `turn.submit` with an existing-session target | Submit to and advance the selected session through the normal agent loop. |
| Message — Continue | `turn.generate` with `continue` | Run the agent at the selected session’s eligible saved head without submitting a new prompt. |
| Message — Regenerate | `turn.generate` with `regenerate` | Fork at the original user prompt and generate in the new UUID session titled `regenerate-<answerMessageId>`. The source stays unchanged. |
| Message — New Session | `sessions.create` | Create a new session pointing at existing ancestry; do not run the agent loop. |
| Session — Update head | `sessions.moveHead` | Change only the selected session pointer after a successful head comparison. |

**Creation is not turn submission or the disabled fork RPC.** `sessions.create` accepts `{name, head, title?}` and returns metadata/head-only `SessionState`. `name` is a new session ID; the default title is `fork-<headMessageId>`, an optional validated title is stored during creation, and later editing remains `sessions.rename`. Both Chat **Fork** and Graph **New Session** capture a saved message and let the user edit this title in the same native modal before any mutation; Cancel/Escape make no request. The graph generates bare UUID IDs through `SessionId.fresh()`. The server validates that the target message exists, derives/registers the authenticated user's website actor, creates the session, then sets its head. An existing name returns Conflict. This sequence is not a single rollback transaction: failure after creation can leave a session record. On an uncertain outcome, inspect the captured session ID through inventory or `sessions.state` before allowing another explicit creation. Do not silently generate and submit another ID as recovery.

**Head moves use an explicit compare-and-set guard.** For `sessions.moveHead`, `expectedHead` must be present: the captured message ID for a nonempty session, or explicit `null` for an empty session. Omitting it is InvalidParams, not an unconditional move. Storage validates the target ancestry and checks the current pointer atomically. A stale guard returns Conflict; missing/cyclic/invalid target ancestry returns Rejected. Saved messages, latest participants, metadata and other sessions are preserved. Head moves do not change the durable metadata revision used by `sessions.rename`.

**Historical tool recovery (Chat and Graph session inspector).** Read `toolRecovery` from `sessions.state` or `sessions.get`, even when history is deferred. Check `observedHead` against the selected session head; refresh after a head change, reconnect or completion of active work. A live `EventSession` does not verify ownership. `active`, `invalid` and `noPoint` have no permitted target. Only `rewind` supplies `targetHead`, `visibleMessage` and `excludedCount`. `rewind` and `noPoint` include unanswered `missing` entries (`messageId`, `callId`, `name`). A prior command may have run. Do not rely on `canContinue` or absence of a hint as authorization.

The shared `ToolRecoveryView` marks missing calls and the visible recovery row outside compact groups. Chat and Graph use the selected session's confirmed transcript, not the Graph branch composer. The review dialog shows the target, excluded records and possible external effects; Cancel has initial focus. After explicit operator confirmation send `sessions.moveHead` once with `confirmRecovery=true`, `expectedHead=observedHead` and `head=targetHead`. The server shares admission with submit/generate, recomputes eligibility and uses storage CAS. Ordinary edits cannot bypass this check on broken paths. Busy, Conflict or loss of acknowledgement requires review and a fresh read, never automatic retry. A successful move pauses; it neither creates results nor starts generation. Resolve uncertain submissions separately via `turn.recover` and history before considering a rewind. See [server contract](../../../server/PROTOCOL.md#historical-tool-recovery).

The Graph head editor treats a conflict or uncertain result as requiring **Reload current head** (`sessions.state`) and user review. The read updates the captured guard but retains the proposed target; it never repeats `sessions.moveHead`. A lost creation or head-move response is not covered by `turn.recover`, which applies to recovery-enabled `turn.submit` and `turn.generate` requests.

**Subscription ownership remains distinct.** Graph owns the global `all` feed and shared session summaries. Selecting a session can additionally mount Chat's canonical `session` feed with inventory refresh disabled. Its publications and locally acknowledged creations/head edits can update Graph even while the global Live feed is paused. Leaving Graph, clearing session selection, or losing visibility/connection releases feeds according to their respective lifecycle owners. Merely hiding the information pane with Escape retains selection; it is not a mutation or a request to cancel execution.

### Optional Chat dictation workflows

These workflows insert transcription text into a draft; they do not themselves send a conversation turn. A later Send uses `turn.submit`.

| Workflow | Methods | Why |
| --- | --- | --- |
| Recorded/batch dictation | `blobs.upload` (`begin`, bounded `append`, `complete`, best-effort `abort`) and `agents.invoke` | Upload one WAV recording and independently invoke `Transcriber-Gemma4` on its audio attachment using the owned website actor. The input may be admitted while upload is still arriving; execution waits for blob completion. |
| Live/streaming dictation | `audio.start`, ordered `audio.append`, `audio.finish` or `audio.cancel`; receive `audio.update` | Stream short PCM chunks to a configured streaming transcriber; reconcile partial/final text and completion/storage outcomes. Does not use generic `blobs.upload` for the live input stream. |

### Methods present in clients but not currently called by a web page

- `sessions.list` and `sessions.get`: browser adapters exist, but current Chat/Graph bootstraps use event subscriptions. JVM/other clients can use these explicit read APIs.
- `events.subscriptions`: server/JVM diagnostic API; not a current web subscription-monitor page.
- `diagnostics.request`: browser diagnostic adapter exists, but no current web-page call site uses it. The REPL has explicit provider-request inspection.
- Disabled methods in the inventory above must not be presented as implemented page features.

### HTTP surfaces that are not JSON-RPC

| Surface | Endpoint | Purpose |
| --- | --- | --- |
| Login/session gate | `GET /auth/session` | Restore/check cookie-backed application identity. |
| Login/session gate | `POST /auth/login` | Sign in with supplied credentials. |
| Application logout | `POST /auth/logout` | End the HTTP session and unmount the application. |
| SDLC Tasks | `GET /api/sdlc/tasks` | Read the tasks collection independently of WebSocket initialization. |
| SDLC Intents | `GET /api/sdlc/intents` | Read the intents collection independently of WebSocket initialization. |

## Sources and maintenance

Verify this document when adding a method, changing subscription bootstraps, introducing pagination/filtering, or wiring a page to a previously unused adapter:

- [Protocol definitions](../../../protocol/shared/src/main/scala/fmgp/yallmo/server/protocol/YallmoProtocol.scala): method names, parameters, result shapes, disabled drafts.
- [RPC dispatcher](../../../server/src/main/scala/fmgp/yallmo/server/OrchestratorRpc.scala): implementation, permissions, advertised capabilities, baseline construction, ancestry and blob reads.
- [Server execution service](../../../server/src/main/scala/fmgp/yallmo/server/application/ServerExecutionService.scala): execution, recovery, diagnostics.
- [Filesystem storage](../../../core/jvm/src/main/scala/fmgp/yallmo/orchestration/storage/StorageFS.scala) and [message index](../../../core/jvm/src/main/scala/fmgp/yallmo/orchestration/storage/StorageStore.scala): actual materialization/counting/range-read costs, distinct from wire shapes.
- [Orchestrator implementation](../../../core/jvm/src/main/scala/fmgp/yallmo/orchestration/OrchestratorLive.scala): ancestry reads and persistence verification during execution.
- [Web application wiring](../../../web-harness/src/main/scala/fmgp/yallmo/webharness/App.scala), [routes](../../../web-harness/src/main/scala/fmgp/yallmo/webharness/ViewRoute.scala), and [browser RPC client](../../../web-harness/src/main/scala/fmgp/yallmo/webharness/OrchestratorWSClient.scala).
- Web models/views in the same directory: `ChatModel`, `ChatSessionFeed`, `SessionInventoryFeed`, `ConversationGraphView`, `ConversationGraphModel`, `GraphBranchModel`, `GraphBranchView`, `GraphSessionReplyView`, `GraphSessionCreateModel`, `GraphSessionHeadModel`, `GraphSessionInfoView`, `GraphMessageInfoView`, `GraphLoadedSkillsView`, `ConversationTitleModel`, `AgentToolsModel`, `SkillsModel`, `ProvidersModel`, `ScalamodeModel`, `VoiceTransfer`, `LiveAudioClient`, `MessageSpeech`, `LoginView`, and `SdlcHttp`.
- [Graph browser regressions](../../../web-harness/vite/e2e/graph-sidebar.spec.js), [RPC tests](../../../server/src/test/scala/fmgp/yallmo/server/OrchestratorRpcSuite.scala), and protocol/frontend model suites: verify creation, head movement, reply-mode separation, paused-Live behavior, selected-head body reads, and loaded-skills summaries.

## Header and continuation lifecycle

All event baselines/deltas and snapshot-bearing history/execution replies carry headers, not message bodies.
Headers include `loadedSkills`, populated by successful `SkillLoaded` tool results as sorted canonical skill/section
references introduced by that message. Other payloads carry an empty list. Skill contents are not added to headers;
message-body content still uses the normal `messages.read` path. These references also travel in live events and remain
subject to existing wire/page limits.

Graph computes each information view's accumulated list locally: follow the selected message or current session head,
collect references along its ancestry, deduplicate and sort them. Moving to a different head removes loads exclusive
to the old branch. A known-empty session has no loaded skills; unavailable/missing ancestry is reported as incomplete,
not as a proven empty list. This is separate from the server/agent available-skills catalog and does not add another
RPC or a guarantee about skills retained after context compaction.

`messages.read` uses direct storage lookup, at most 32768 surrogate-safe UTF-16 code units per chunk, with consistent
metadata/total/offset/EOF validation. `None`, `Some("")`, and complete `Some(text)` are distinct shared-contract states.
`events.read` assembles fixed JSON pages or referenced deltas before canonical publication. Event pages are bounded by
128 entries and encoded bytes, with 32 MiB/4096 retained entries per connection and five-minute expiry; unsubscribe,
EOF and disconnect clean them up. Terminal turn/branch continuations reserve one of eight slots before execution,
retain at most 32 MiB each, and keep existing unknown-outcome/recovery semantics if lost after execution. They never
replay mutations. Raw `agents.invoke` remains an explicit full-Message/hash-preserving contract. See PROTOCOL.md for
wire envelopes and limits. Browser startup/graph rendering performs no body fetch. Chat cards load on expansion;
explicit Graph inspection loads only the selected confirmed message or selected session's current head, not every
message in its ancestry. The loaded-skills list can render before that body read completes. Pending objects remain
local and may not be fetchable.

**Session archiving in Chat and Graph.** Archive/Unarchive sits beside Reload history and uses `sessions.archive` with the observed metadata revision. The existing durable `meta.archivedAt` is the archive value (absent means unarchived, including legacy records); there is no duplicate boolean. Archiving only organizes sessions: history, drafts, current selection and execution remain intact. The sidebar hides archived inventory entries by default; Show archived exposes them for reopening and unarchiving. Graph inventory remains complete. Confirmed metadata updates flow into both Chat and Graph; stale revisions and unknown outcomes require explicit Reload archive status (`sessions.state`) before another attempt. Reconnect never replays the mutation. Viewer connections do not advertise or display this operator action.
