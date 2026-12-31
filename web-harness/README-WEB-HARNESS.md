# Web harness

Scala.js / Laminar session inspector and authenticated browser chat. See [the server guide](../server/README-SERVER.md) for development,
production bundling, embedding, API documentation and security boundaries.
For keyboard shortcuts, modes and dictation keys, use the [client controls quick reference](../docs/CLIENT_CONTROLS.md).

The interface uses a dark theme by default, including native form controls and dialogs.
Shared color tokens live in `vite/style.css`.

## Layout

- `src/` — Scala.js sources and tests.
- `vite/` — JavaScript, CSS, HTML, JavaScript tests, Vite config and npm manifests.
- `vite/node_modules/` — npm-managed dependencies (ignored by Git, retained by `sbt clean`).
- `target/scalajs-dev/` and `target/scalajs-prod/` — sbt linker output.
- `vite/dist/` — production bundle embedded by the server.
- `target/vite/cache/` — Vite's generated cache.

Run npm from `vite/`, or use `npm --prefix web-harness/vite` from the repository root.

```sh
# Repository root:
npm --prefix web-harness/vite ci
sbt 'webHarness/fastLinkJS'
npm --prefix web-harness/vite run dev
```

The backend must be running on loopback port 8080 (`sbt 'server/run --storage ./zzz'`). Vite uses `host: true` to listen
on all interfaces, including Docker, and proxies `/rpc` with `ws: true` to `ws://127.0.0.1:8080`, preserving the real
browser Origin. It also proxies `/api/sdlc` over HTTP to `http://127.0.0.1:8080`. Keep the dev server/proxy private: publish Docker's Vite port on host loopback only (for example
`127.0.0.1:5173:5173`), or use a trusted network. Backend loopback binding alone does not protect the Vite proxy.

Static assets and SDLC inspection use HTTP; other application requests and attachment bytes use JSON-RPC. No Scala.js/Vite sbt
bridge is needed: Vite imports the output of the separately-running linker. For the frontend served by the backend on port
8080, manual `sbt 'server/run …'` does not rebuild the SPA; run `sbt 'server/bundle'` first. The SBX systemd service
`yallmo-dev.service` already runs `server/bundle` before launching the backend on every start/restart, including the UI's
**Rebuild & restart**, so no separate bundle command is needed for that workflow.
Eight hash-linked navigation links provide chat,
an interactive timestamp-based conversation DAG,
registry agents with separate on-demand tool and skill inspection, the Skills explorer, stored blob IDs, the Scalamode playground, SDLC inspection and Providers. Sessions are available
from the conversation sidebar, sorted by `meta.updatedAt` (falling back to `meta.createdAt`), newest first.
Unknown dates come last; equal dates use session ID order. These audit dates track metadata changes, not message activity.
Nonblank session titles appear in the sidebar, Chat heading, graph session markers, graph search results and session inspectors.
Session IDs remain the fallback and are also shown in graph inspector details and titled search results for disambiguation.
Use **Filter by title or ID** in the sidebar, or in the **YALLMO** drawer on phones, to narrow the list as you type.
Matching ignores case and searches titles and IDs, not message content. Use **×** to clear the filter or **Show archived**
to include archived conversations.
Sorting and titles update on inventory reloads and live session updates without changing selection or drafts.
For a saved conversation, use the pencil beside the Chat title or the title in a graph session inspector.
**Rename conversation** in the command menu edits the selected graph session without leaving Graph, or the current Chat session otherwise.
The inline editor is prefilled; Enter/Save commits, Esc/Cancel discards edits, and **Reset title** explicitly restores
session-ID presentation. Clicking elsewhere does not save. The pencil and editor buttons have at least 44px touch targets;
there is no double-click/double-tap gesture or hover-only control. Saving does not alter the message draft or run an agent.
The editor appears only when the server advertises Operator `sessions.rename`. It captures the metadata revision when
opened; conflict/uncertain replies retain the draft and require **Reload latest title** before another explicit save.
The refresh preserves the draft rather than silently overwriting either the user's input or the newer server title.
Chat and Graph share an application-owned, session-keyed editor model. Graph edits never select or load a Chat conversation.
Live head/metadata updates do not remount an open editor or replace its draft. Acknowledged edits update graph labels and
sidebar summaries even with Live paused, without restarting subscriptions, moving messages, fitting the viewport or changing branch drafts.
Empty, unknown and former Sessions hashes open Chat. Reconnect refreshes the active view; requests from an unmounted tab cannot update
the current view. Function-call JSON is pretty-printed. Tool-result objects show compact inline scalar fields
(e.g. exitCode, timedOut, truncated) and labeled output with decoded line breaks; unknown fields are retained and
invalid JSON falls back to literal text. Tool calls/results and long messages start collapsed to their header line;
the header toggle expands the body and attachments without a separate text disclosure row. Short messages start open.
The settings **Compact view** toggle starts enabled and is not saved. In Chat only, it groups consecutive reasoning,
tool-call and tool-result messages into gray, keyboard-accessible disclosures. Groups without a newer assistant
response start expanded and automatically collapse when that response arrives; each group can also be toggled manually.
Turning compact view off restores the individual cards. This changes presentation only, not history or model context.
Message identity is available beside the UTC timestamp, formatted as `YYYY-MM-DD HH:mm:ss`.
Chat and Graph share the full-height conversation layout, header spacing and bottom composer styles. The graph canvas
fills the remaining space between its controls and composer; typing stays visible without scrolling the whole page.
Graph reuses columns after short forks finish, reserving node/label space and ancestry-edge intervals. Existing message
coordinates never move on append, refresh or filtering; session markers remain distinct below their heads. A bounded
elbow router allows crossings/dotted fallback edges on pathological dense fixed layouts, rather than moving old nodes.
Click/tap opens details and replies in a resizable sidebar beside the graph viewport, not over the canvas. Resizing
changes the available graph width without moving message coordinates or automatically refitting the graph. Explicit
history focus and message navigation use the actual canvas dimensions. Narrow layouts stack details below the graph
so neither pane covers the other.
Both message and session details show **Loaded skills**, derived from the selected message or session head’s ancestry.
The list is sorted and deduplicated, preserves section references, and updates when the head or available ancestry
changes. It uses message-header metadata, not the available-skills catalog or extra message-body downloads.
The quiet toolbar has search, **Branches** (All / Current / Current + fork), **Author**, and a default-on **Live** checkbox.
Author defaults to **ALL**. **ME** matches the logged-in user's server-provisioned author IDs.
Current shows focused ancestry and every descendant of the selected node; Current + fork keeps alternative branches at
all ancestral splits, including their descendants and session markers. Selecting a newer fork never hides earlier forks;
unrelated conversation roots remain excluded. Before selection everything is visible. Search always finds global
inventory and reveals hidden results; All restores all nodes at their original coordinates. Filters never change drafts,
submit parents or storage. There is no permanent node list or extra refresh/fit/zoom/pin/close toolbar.
Graph uses `events.subscribe` / `events.update` on the shared WebSocket while Live is on, mounted, connected and visible,
including read-only viewers. There is no polling timer or recurring inventory read. Callback registration precedes subscribe;
early events and pending observations are bounded to 128 events/operations and 2 MiB UTF-8 JSON each. Canonical session
revisions prevent stale pointers; deltas preserve other sessions. Pending messages are inspectable, not proof of persistence
or selectable composer parents. Uncertainty/gaps/overflow trigger at most one read-only resubscription, never authoring replay;
optimistic ghosts are removed explicitly without discarding confirmed branches or surviving geometry.
Live off invalidates callbacks/unsubscribes and freezes sidebar summaries too; reconnect/keyboard refresh cannot bypass pause.
Live on/visibility return catches up with a fresh baseline. Own branch responses merge while paused or before bootstrap.
Graph reconnect suppresses Chat-owned list/history reads; returning to Chat reloads stale saved history before Send without
losing its draft or resetting continuation. Reconnect is automatic and bounded after transient socket loss; explicit Reconnect remains available. Pushed updates preserve viewport, filter, selection,
search and persistent inspector; sidebar upserts never reload Chat transcripts. External-process filesystem writes are not watched.
The bottom **Reply from** composer sends an unnamed branch from the exact selected stored message using the shared
configured agent. It runs the full model/tool loop on persisted ancestry, creates no session and moves no pointers.
Session/missing-node selection clears the parent. Drafts/pending work are independent of Chat; edits and new selection
cannot retarget an in-flight request. Failures may leave saved objects/tool effects: inspect the DAG and explicitly allow
a new submission before repeating uncertain work. There is no automatic retry. See the linked graph guide for API/safety details.
See [Conversation DAG inspector](../docs/CONVERSATION_GRAPH.md) for navigation, push/lifecycle, layout details and
best-effort branch persistence limitations. Persisted prompt/tool/reply artifacts can appear during a pending branch; automatic
reads never retry a branch or clear its explicit recovery gate.

## Development rebuild and restart

Controls & settings shows **Development → Rebuild & restart** only for an authenticated administrator
(`initialize.identity.admin: true`) when `initialize.methods` also advertises `server.restart`. Admin alone does not
establish host support. Set `admin: true` on the intended existing `users.<name>` entry in the private server config
(default `false`). The standalone host automatically detects support only on Linux inside the validated exact
`yallmo-dev.service` user-unit cgroup, with no restart flag. Manual/unsupported hosts run normally without the control. The native confirmation dialog focuses Cancel and
warns that all users' active work is interrupted, drafts must be saved and signing in again will be required.
Confirmation submits one empty-parameter RPC; it never sends shell commands, unit names or filesystem paths.

The UI pauses normal WebSocket reconnection and disables local execution controls, then uses read-only HTTP session
checks to wait for the login gate. A lost acknowledgment/InternalError is uncertain, not permission to resend.
A live old session does not trigger a reload. A 401 after the host returns reloads the document for fresh assets and
sign-in. Waiting is bounded to twenty minutes; build/start failures require log inspection and manual systemd
recovery. Polling retires on logout/unmount. Explicit authorization/contract rejection restores ordinary connection
handling without resending restart. See [SBX setup](../docker/yallmo-sandbox/kit-yallmo/README.md).

## Skills inspection

Agents offers **Inspect: [Tools] [Skills] [Instructions]**. All three are independent, on-demand reads.
Available skills stay hidden until **Skills** is clicked, then appear as linked names only. Clicking **Skills** again
hides and discards the result. Inspecting again makes a new
read-only server request. Select a name to open
`#/skills/<name>` with the catalog collapsed and the skill reader visible. Registered-only/presence agents have no
inspectable configured context; they are not presented as agents with zero skills.

The Skills page uses a compact, paginated catalog **above** the full-width detail reader, with no second sidebar.
Search name/description, filter automatic discovery policy or effective agent access, then select a skill. Detail sections
show instructions, supporting Markdown documents, application metadata and effective configured-agent availability.
Documents have bookmarkable links, sanitized Markdown previews, source views and explicit copy actions. Catalog search
and filters survive page navigation. Application metadata is descriptive only and is not sent to model contexts.

Inspection is read-only: no inference, tool invocation, conversation-context injection or skill-file reread. Agent access
uses the same lazy adapter/context resolution as tool inspection. The filesystem catalog is a startup snapshot; **Refresh**
rereads that snapshot, not disk. Restart the server after skill-file changes. Discovery warnings remain visible even when
the catalog is collapsed. Availability and document contents are loaded on demand; late replies are invalidated on
selection changes, unmount and disconnect, with no implicit retries.

## Shared Markdown and code blocks

SDLC descriptions/steps and all server message cards (Chat and Graph) share the
sanitized Markdown renderer. Fenced `scala` blocks use highlight.js with only the Scala grammar bundled, in the shared
dark palette. Language tags are case-insensitive; unknown/unlabeled languages and Scala blocks over 50,000 characters
remain readable plain code. Inline code stays inline.

Explicitly closed `mermaid` fences render client-side as sanitized **SVG documents**, including Chat, Graph inspectors
and SDLC. There is no diagram image, image fallback, Blob image URL, download or server-side rendering endpoint.
Unclosed fences remain readable code (including responses still arriving). Click/tap the diagram to open a native
full-viewport dialog; Enter/Space on its focusable preview does the same. The dialog contains only the diagram and a
top-right **✕** close button. Escape works from both the diagram (forwarded over its private channel) and the dialog.
Closing restores focus to the preview and removes the fullscreen frame; reopening starts fitted.

On desktop, dragging **text** uses native selection/copy. Dragging **anything else** (background, boxes or edges) pans
the SVG. Wheel zoom is bounded to 1–8× fit. Keyboard +/−, arrows and 0 provide zoom, pan and reset without a toolbar.
The SVG document's viewBox changes; there is no image representation or Select/Pan mode. On touch/pen input, custom
navigation does not capture pointers, cancel events, or set `touch-action:none`. Mobile pinch zoom, drag scrolling and
long-press text selection belong to the browser. Ctrl/Meta wheel remains browser zoom as well. A short primary tap on
the preview opens fullscreen without cancelling native touch gestures; selection drags/long presses do not open it.

Mermaid is lazy-loaded; no source is sent to a remote renderer. It renders in a fresh offscreen opaque `srcdoc` iframe
with `sandbox="allow-scripts"` and **no same-origin permission**. A separate opaque display iframe receives only
sanitized/validated SVG and a small application-owned interaction runtime. Diagram-supplied scripts, callbacks, links,
HTML/foreignObject, image resources, active SVG mutation and focus injection are stripped. SVG never enters the app DOM.
Each sandbox CSP permits exactly its own trusted runtime's SHA-256 hash, inline styles, and no connections, images,
fonts, frames, objects, base URLs or form submissions. The interaction runtime can only request open/close via a private
MessageChannel; it cannot access application DOM/storage. Serialized `"null"` origins are never used as identities.

Vite bundles the two runtimes into a lazy JavaScript module and emits `diagram-script-hashes.txt` as build metadata.
The app HTML's CSP meta and packaged server CSP authorize those exact two hashes—not arbitrary inline scripts/eval.
The server reads that packaged metadata once and accepts only exactly two distinct, well-formed hashes. Missing, unreadable
or malformed metadata warns once and authorizes neither runtime; other app functionality remains available. The metadata
is not an HTTP route. All server documents still deny
framing; there is **no** renderer-HTML route or special framing exception. The client creates every sandbox document.

A shared queue serializes rendering. Each task has a fresh document, a 15-second deadline and abort cleanup. Source
is capped at 50,000 characters, edges at 500, and returned SVG at 5 million characters (JavaScript string length).
This is not a hard CPU/memory quota. Displays have a 15-second readiness deadline. Failures show the original source
and a local notice without blocking later diagrams. Developer-console diagnostics use fixed reason codes (unsupported
source, runtime loading, render/display setup or timeout, renderer failure, rejected SVG), never diagram text, SVG, raw
exception messages or stacks. Construction validates runtime metadata before owning ports/timers; subsequent setup or
handshake failures release resources immediately. Unmount closes/removes frames/viewers/ports and cancels late work.
Mermaid accessibility metadata names the frame and is retained in SVG. Preview aspect-ratio sizing reserves space.
The card, iframe document and root SVG canvas are transparent; the child explicitly mirrors the embedding color scheme
to avoid an opaque browser canvas on dark pages. Node/label colors remain unchanged.
Unrelated message appends/metadata updates do not remount existing diagrams; Raw/processed switches deliberately do.

Configuration remains application-owned with strict security and HTML labels disabled. Attribute-free `<br>`, `<br/>`
and `<br />` are canonicalized as text line-break syntax. Standalone `classDef` and `style` target one simple ASCII
identifier. `linkStyle` targets `default` or comma-separated zero-based edge indices (0–499, referencing existing edges).
All three accept only comma-separated `fill`, `stroke`, `color` (3-/6-digit hex), `stroke-width` (0–10, unitless or `px`)
and `opacity` (0–1) declarations. Flowchart `class` assignments accept simple ASCII identifiers and comma-separated node names.
Arbitrary HTML/CSS, named/function colors, backslash escapes, images/icons and configuration in source remain unsupported. Validation runs before rendering and inside the renderer, then output is sanitized/resource-checked
while detached before display. Display CSS disables animations. Raw retains the original editable source.

Run `npm --prefix web-harness/vite run test:diagrams` for diagram browser validation. Its dedicated Playwright config runs
`npm run build` **before** starting the test server, including when invoked directly. It tests both the development
renderer and a separate production-bundle spec against newly generated CSP hashes, rather than relying on stale `dist/`.
Like the existing frontend build, it bundles already-linked Scala.js output: refresh `webHarness/fastLinkJS` and
`webHarness/fullLinkJS` first when changing Scala code. `test:recovery` retains the development diagram cases without
requiring a production bundle. The synthetic auth/RPC fixture is shared by both specs.

Every Chat and Graph message card has a **Raw** toggle beside **Read**. Markdown is the default; Raw shows the exact
original message content as selectable plain text, including Markdown markers, code fences, whitespace and unformatted
tool JSON. Clicking Raw on a collapsed card expands it and loads its content through the existing on-demand read path.
The setting is local to each card, survives collapse/reopen, and does not change stored content, attachments or speech.
Click Raw again to return to the processed view.

Scalamode tool calls with the known `{"code":"..."}` arguments display as syntax-highlighted Scala source,
decoding the JSON string once and preserving the source literally (including Markdown fences inside code).
Bash tool calls with `{"command":"..."}` arguments display as a terminal-style panel with a `$` prompt,
showing the decoded command literally, including multiline scripts. This is display-only: commands are not executed
by the browser, and embedded HTML/Markdown remains text.
Other tool calls and malformed/unknown Scalamode or Bash arguments keep their pretty-printed, literal JSON display.
Decoded tool-result blocks and Scalamode output/logs preserve whitespace
and literal Markdown outside top-level fenced blocks, while supporting Scala highlighting and Mermaid inside fences.
Raw HTML is never executed, Markdown image URLs never load, and code text remains selectable. Metadata, Read speech,
attachment controls, stored content and SDLC Copy Markdown/Raw JSON exports are unchanged.

One application-root WebSocket to `/rpc` is shared across tabs, initialized on mount and closed on unmount/unload.
Transient closure triggers up to five initialization retries, with jittered 1/2/4/8/16-second backoff. The toolbar shows
retry progress; **Reconnect** starts a fresh series after exhaustion. Connection/attempt starts, scheduled retries (with
attempt number and delay), successful reconnection and final failures all use `UiNotifications` (toasts plus console logs).
Authentication/policy, protocol and oversized-message
closures do not auto-retry. Logout/unmount cancels retry and recovery timers. Failed queries/writes are never replayed.
Browser notifications and console preserve the close code, bounded single-line reason and `wasClean`; code 1006 often
has no reason because no close frame arrived. Browser error events wait for the following close event rather than hiding
its details. Server-initiated limit/auth/event-sender closures log their reason and connection ID.
Temporary `/auth/session` network failures preserve the mounted application/drafts; a confirmed expired session still
returns to login. This is connection recovery, not persistent draft storage across page reload or logout. Attachment downloads validate
and assemble bounded base64 chunks into a local browser Blob (64 MiB maximum), with local object-URL cleanup and
visible partial-transfer errors. There is no HTTP blob fallback; Fetch is used only for SDLC inspection.

The browser depends on `protocolJS → modelJS`, using the shared JVM/JS JSON-RPC/application protocol and domain types.
There is no direct source inclusion or JVM core dependency. SDLC uses a small browser projection backed by the full JSON AST,
not duplicated core PlanTask/PlanIntent codecs. The cross-projects use
`shared/src`, `jvm/src` and `js/src`; System One/macros are included and tested on both platforms.

## Agent tool inspection

Open **Agents** (`#/agents`) and click **Tools** in the Inspect row on a configured agent. The read-only `tools.list` request shows
its effective tool and function counts after capability filtering and tool wiring. Tools are grouped under their tool keys;
each function key is a keyboard-accessible disclosure, collapsed initially. Expanding a function shows its description
directly, with a separate disclosure for input-schema/raw function JSON. An empty list is explicitly identified; presence/human and registered-only IDs have no configured tool
context and their inspection button is disabled. Inspection resolves the same cached local agent context used for execution,
but does not run inference or execute tools. Scalamode entries include an **Available Scalamode services** section:
each bound service has its own initially collapsed disclosure labeled with its parameter and API types. Expanding it
shows its description and supplied Scala interface declarations/method signatures. An expandable
**Built-in Scala API (tool / ZIO)** reference is also available. Partial read/list bindings show only permitted methods. Pure bindings
explicitly report no additional services; bindings without interface documentation say so rather than guessing.
The full LLM tool description is shown inline inside its function, like other function descriptions. No RPC endpoints, tickets, dispatchers, artifact paths
or private runtime implementations are included. After inspection, clicking **Tools** again hides and discards the result. Inspecting again makes a new read-only server request; there is no Expand action.
Failed requests can be retried explicitly using **Retry tools** / **Retry skills**. There is no source/configuration reload action.
Reconnect, page refresh and leaving the page discard inspection state; late replies cannot overwrite a new view.

## Agent instruction inspection

On **Agents**, click **Instructions** to fetch `agents.instructions` for that configured agent. It shows the complete
provider-neutral system instruction text, including configured guidelines, the default workspace snapshot when applicable,
and the effective skill advertisement/activation/search guidance produced by the same final-input projection as execution.
Tool/function schemas remain in **Tools**, rather than being duplicated in **Instructions**; providers receive them as
separate request fields, not system-prompt text. Instruction content is rendered as text, never interpreted as HTML or Markdown.

This is a fresh default-context preview, not a stored conversation request or provider-internal prompt. It excludes
conversation directives, history, previously loaded skill bodies, and provider-owned instructions. Provider-free agents
explicitly report no model instructions. No inference, function invocation or history write occurs. Resolution may lazily
initialize configured adapters and validate roots, as with tool inspection. Clicking **Instructions** again discards the
result; retry is explicit after errors, and leaving/reconnecting invalidates late replies. Prompts are not abbreviated;
an oversized response fails under the existing wire limit rather than silently truncating the content.

## Providers and ChatGPT login

Open **Providers** (`#/providers`, NORMAL shortcut `p`) on a configured server as a trusted Operator. This lists existing
provider IDs/types and credential presence only; it does not test whether credentials are valid. For a ChatGPT profile,
click **Log in** / **Reconnect login**, open the OpenAI authorization link in a new tab, and approve access. Paste the
full final `http://localhost:1455/auth/callback` URL (including code and state) into the private field, even if that
localhost page fails to load. Click **Complete login**. **Login saved and active** means new requests use the tokens
immediately, without restarting the Yallmo server. Already-running requests keep their existing connection. If the
server can only save (for example, a profile added after startup), it explicitly reports that a restart is required.

All provider-management traffic uses the existing WebSocket (`providers.list`, `providers.login.start/complete/cancel`).
OpenAI login itself opens separately over HTTPS. Tokens and PKCE verifier remain server-side; the callback field is
transient, cleared on submit and tab exit, and never enters chat/history/browser storage. Pending attempts survive tab
navigation but expire after 15 minutes and are dropped on disconnect. A pending start/save disables toolbar reconnect;
network loss makes the outcome uncertain. Reload providers before starting another login; nothing is replayed.

Cancel discards only a still-pending attempt, not an exchange already underway. New provider creation, endpoint editing,
logout and general configuration reload are intentionally excluded. Successful login updates only the selected
provider's live credentials and lazily rebinds its dependent agents, preserving their existing filesystem capabilities. Automatic token refresh is not the Reconnect button: it
already occurs during inference and remains memory-only. Every authenticated account is an Operator;
restrict this administrative interface to trusted users and use HTTPS/WSS or a secure tunnel for remote access.

## SDLC inspection

Open **SDLC** (`#/sdlc`, NORMAL shortcut `8`) to inspect stored **Tasks** and **Intents**. The page reads
`GET /api/sdlc/tasks` and `GET /api/sdlc/intents` independently over same-origin HTTP, bypassing browser caches.
Each endpoint must return a **bare JSON array** of full stored objects. Tasks have a nonempty string `id`, an explicit
plain-text `title`, and a Markdown `description` (default empty). Intents retain `text`; legacy text-only records are
also readable. All fields are retained, including timestamps, relationships, task state, archives and unknown fields.
There is no core dependency, schema simplification or editing API.

Cards use a compact inline header: **ID · state · completed/total steps · title** (with archive badges where relevant).
The step count is text-only, without a progress bar; long headers wrap naturally on small screens. Task titles are explicit
(inferred from Markdown for intents/legacy records). Expand a card
with its native button (mouse, Enter, or Space) to read the Markdown narrative, ordered read-only steps, assumptions,
and relationships. Relationship buttons reveal, expand, and focus the target task/intent, clearing filters and showing
archives when necessary. **Copy Markdown** and **Raw JSON** sit together in the header, available even when collapsed.
Raw JSON sits near the +/− control and toggles the complete stored object independently
of the description. Missing/unloaded targets are shown as disabled buttons. Step completion remains independent
of task state; this page never writes planning data.

Search matches IDs, narrative, step titles/descriptions, assumptions, and relationship targets. The task-state filter
applies only to tasks. Archived records are hidden by default and can be included with the archive checkbox. Counts
show visible versus loaded records. **Copy Markdown** exports the task title as a heading, description, and checkbox
steps (or the intent narrative). Clipboard denial/unavailability produces a visible error. There is no separate
Markdown-source disclosure. Raw JSON retains all metadata and unknown fields.

Markdown is parsed with Marked and sanitized with DOMPurify through a mount-owned Vite/Scala.js bridge. Raw HTML is
shown literally, Markdown image URLs never load, and only inert formatting/table/link elements are allowed. Link URLs are
restricted to HTTP(S)/mailto (including relative HTTP(S) URLs), with `noopener noreferrer` in a new tab. A missing/failed
bridge falls back to plain text, never unsanitized HTML. The same bridge is used by message cards throughout the app.

Fenced `scala` blocks in task/intent narratives and step descriptions receive syntax highlighting.
Fenced `mermaid` blocks use the shared sandboxed renderer, safe formatting subset, selectable SVG-only display frames and native fullscreen viewer described above. No diagram source is sent to a remote renderer. Invalid/unsupported diagrams or
loading failures show a notice and the original source. Unmount cancels queued/in-flight work and releases viewers/URLs.

Raw HTML/SVG fences and other code languages remain escaped code, not executable previews. Unmount cancels late
updates and removes temporary rendering containers when pending work finishes.

Each section has independent loading, empty, filtered-empty, and error states. **Refresh** (or NORMAL `r`) reloads both
sections once; there is no polling or automatic retry. Late responses from older refreshes or an unmounted page are
ignored. Requests already in flight are not aborted.

SDLC reads do **not** use `OrchestratorWSClient`, RPC initialization, a selected agent or a connected WebSocket.
The existing application shell still attempts its ordinary WebSocket connection for other views; a disconnected status
or connection notification does not block SDLC HTTP reads. Reconnect can also refresh the active page.
Standalone server startup creates the shared SDLC service and serves both HTTP endpoints, even without an agent
configuration. Data comes from `<--storage>/sdlc/tasks.jsonl` and `intents.jsonl`. HTTP inspection requires the authenticated session cookie,
but no connected WebSocket or agent allowlist; keep this sensitive read surface private. Vite's
HTTP development proxy forwards these same-origin requests to the backend.

Focused checks: `sbt 'webHarness/testOnly *Sdlc*Suite'` and `npm --prefix web-harness/vite test`.
Model/decoder tests cover independent loading/errors, stale responses, unmount/remount, structured fields, search and
archive/state filters, Markdown export, and full-object retention. JavaScript tests exercise formatting and sanitizer
behavior in jsdom. Headless browser smoke checks with mocked HTTP verified keyboard expansion, sanitized Markdown,
read-only checklist progress, copy/export, raw JSON, filters, navigation to archived tasks and related intents, refresh
recovery after an independent endpoint failure, and a nonoverflowing 375px viewport. HTTP route tests also cover full
metadata, readonly behavior, empty stores and sanitized failures.

## WASM Apps

Select **Open application** on a confirmed build in Chat, including compact view. The route `#/wasm/<message-id>` always refers to that result, not a mutable name or the latest build. **WASM Apps** (`#/wasm`) lists saved builds with the selected conversation branch first. The list reads paged metadata, not every attachment. Opening a build does not execute it.

- **Preview** → **Run** downloads the module in bounded chunks and starts the interactive app locally. Anyone who can read the artifact, including a Viewer, can run it. **Restart** starts fresh from the same bytes. **Stop**, switching builds and leaving the page discard the app state.
- **Source** shows the recorded input when the matching call can be verified. **Console** shows local runtime status and errors. The app does not send its interactions or results to the agent.
- The first runtime is `blood-ui-v1`. The packaged Harness supplies the trusted host and a dedicated worker. Only that worker gets permission to compile Wasm; the page's script policy is unchanged. Generated JavaScript, WASI and arbitrary `.wasm` attachments are not accepted. The [Canvas host](vite/blood-ui/README.md) supports interactive controls, text runs, quads and strokes, not GPU-only drawing planes. [Server setup](../server/README-SERVER.md#bloodcode) is needed to create new builds, not to compile in the browser.

To test the Viewer flow with the real [switches fixture](../docker/yallmo-sandbox/kit-blood/examples/preview/switches.blood), run after `webHarness/fastLinkJS` with a provisioned kit and Playwright Chromium:

```sh
yallmo-blood wasm < docker/yallmo-sandbox/kit-blood/examples/preview/switches.blood > /tmp/switches.wasm &&
YALLMO_SWITCHES_WASM=/tmp/switches.wasm npm --prefix web-harness/vite run test:recovery -- wasm-apps.spec.js
```

## Scalamode

Open **Scalamode** (`#/scalamode`, NORMAL shortcut `7`) to run a Scala string without asking an LLM to generate or execute
a conversation turn. Choose an agent using the **same toolbar picker as Chat**, edit the code, and use
**Run scalamode** for restricted Scala execution. Both views use the current conversation's selected agent;
Scalamode has no separate agent selection. The shared agent picker and run button are disabled while a request is pending.
The page sends an ordinary `agents.invoke` message containing
`ToolCall(name = scalamode, argumentsJson = {"code":"..."})` and displays its correlated `ToolOutput`:
stdout/result, compiler/runtime diagnostics, typed timeout outcomes, exit code and truncation metadata.
The result panel shows `compilationTime`, `executionTime` and `totalTime` in milliseconds (`ms`), including failures
and timeouts. Execution time includes Scala CLI/JVM startup, not only snippet evaluation; total time also includes
executor setup and cleanup. Skipped or unmeasured timings display `0 ms`. The additional optional
`executionSetupTime` measures execution launch until the host observes snippet evaluation starting, including
CLI/JVM/ZIO startup, RPC connection when used, and a small polling/scheduling delay. It is part of `executionTime`,
not additional time. Missing setup measurements display `Not measured`, including older saved results and attempts
that never reach evaluation.
The default example is `ZIO.succeed(List(1, 2, 3).map(_ * 2).sum)`, a ZIO program that needs no bound services.
The browser sends only code; any extra API must be explicitly bound by the selected agent/host.
Editor text is treated only as text; no Markdown/HTML is executed by the browser.

A configured backend, initialized Operator and advertised `agents.invoke` method are required. Tool availability and
the selected agent's capability allowlist are checked by the server, not inferred from the agent selector. Scala CLI
must exist on the backend; restricted execution also needs the pinned offline compiler cache. `ApplicationTools`
registers the restricted tool.
Unavailable or denied tools return server errors. The backend API accepts only `{"code":"..."}`; retired `mode` fields are rejected as unknown.
Compiler restrictions, injected `tool.api` helper and execution limits apply to default and service-bound calls.
Filesystem access uses native read tools or explicitly opted-in service APIs such as `reads.readFile`, not an
automatically injected `fs` capability.

Source, pending state and the last result live at application root and survive tab navigation, not
page reload. Editing while running does not change the submitted code. Double clicks cannot
submit twice; only a matching author/parent/call ID/tool name response is accepted. Reconnect is blocked while a run
is pending. Disconnect invalidates stale callbacks and never replays the request: admitted backend work may finish.
Inspect the conversation graph before a manual repeat after an uncertain outcome. The input and response are stored
as independent messages visible in the graph, without creating a chat session. Leaving the page does not cancel execution.

## Read messages aloud

**Per-user default:** Set `users.<name>.defaultTTS` in [yallmo.yaml](../docs/examples/yallmo.yaml) to choose the initial voice and Auto-read state. For a local `providerId`, omit `voice` to use the first entry for that provider in the ordered `tts` list. An explicit `voice` must match an entry for that provider. Omit `providerId` or set it to `browser` to use the browser's default voice (no `voice` needed). `autoRead` defaults to `false` within this block. Omitting the whole block keeps the browser voice and its saved Auto-read preference. The setting does not change the backend default or any `TtsAgent`.

**Local voice:** Configure the ordered [`tts` list](../docs/examples/yallmo.yaml), start the selected service and restart the server with the updated Web Harness. As an operator, open **Controls & settings → Read aloud** and choose **Local · Piper · en_US-lessac-medium** or **Local · Kokoro · af_heart** in the example configuration. Changing voices stops the current queue. Click **Read** on any card with loaded visible text, including user messages, commentary and tool output. No saved message or session is required: pending and detached text can be read too. The client prepares and segments text once, then calls the operator-only `speech.synthesize` with the advertised `voiceId`. Complete WAVs return inline; playback never invokes an agent, uploads, downloads blobs or persists messages/audio. Short segments and a 512 KiB decoded WAV cap fit the unchanged 1 MiB WebSocket limit; a typed oversized-audio error splits only the unplayed segment. Reconnect invalidates old voice choices; no implicit engine/browser fallback. If autoplay is blocked, click **Play** in the panel.

**Saved audio is separate:** explicitly invoke a configured `TtsAgent` (for example `narrator`) with `User(text)` to persist the input, child `AudioAttachment`, and generated WAV. This path does not depend on Read choices and works with `tts: []`. See [the two-path contract](../server/PROTOCOL.md#local-speech-optional) and [offline migration for legacy playback stores](../server/PROTOCOL.md#legacy-speech-stores).

Both voices use the same speech preparation: Markdown links retain their labels, Mermaid blocks become “Diagram”, fenced code becomes “Code block”, and tables use the first header followed by “table”. Punctuation provides a short pause. The original message stays unchanged.

Local Read and Auto-read play the first clip as soon as it arrives. Once playback starts, the frontend requests subsequent clips in order, one at a time. It buffers up to three minutes of audio **excluding the playing clip**, reserving the maximum 90 seconds before each request. It can therefore pause below three minutes and refill as clips start playing. Separate byte and clip limits bound memory use. **Reading 1 of 3 (4)** means clip 1 is playing, 3 clips have been downloaded and 4 are planned. **Preparing 4** identifies the clip being synthesized. If an oversized clip is split, the total updates without counting the rejected request as a download. Stop releases the buffer and prevents later requests, but doesn't undo synthesis already accepted. A configured `autoRead: true` enables the initial local voice. **Local Auto-read requires fresh opt-in** after manually selecting a local voice, changing voices or reconnecting. It works independently of browser speech support. Consent lasts only in memory and never inherits the saved Browser setting. Switching back to Browser restores the browser Auto-read preference.

**Browser voice (default):** Each message card (including tool messages and server-observed pending messages) has a small **Read** button. It reads the prepared message content using the browser's default voice. It does not
read card metadata or download attachments. Click **Stop** to cancel; reading another message replaces playback.
Leaving the card's view, page exit and application unmount stop playback.

**Read aloud** sits between **Agent** and **Live dictation** in the right settings panel and phone drawer. During
manual or automatic playback it shows **Preparing** or **Reading** and a shared **Stop** button. Closing the drawer
does not cancel speech. The saved assistant card also shows Stop during Auto-read if its conversation, ID and text
match the completed reply. The terminal head alone may refer to a different kind of message.

**Auto-read** defaults to Off. Browser mode remembers only its boolean preference in browser local storage (when
available); Local mode requires the separate, temporary consent described above. When On, new successful submissions made through
Chat read their final assistant answer once, after execution completes, only while that conversation is active and Chat
is visible. Intermediate commentary, reasoning/continuations, tool traffic, historical messages, and turns submitted by
other clients are not automatically read. Opening/reloading history or enabling the toggle never replays old replies.
Turning it Off, switching conversations, leaving Chat, hiding the page or disconnecting stops playback. Microphone capture
suppresses automatic playback without queueing it for later. Existing per-message Read/Stop controls remain available;
the keyboard Stop speech command also stops automatic playback without disabling the preference.

Browser reading uses native `speechSynthesis` and does **not** require a configured `Transcriber-Gemma4`, a microphone, a backend
request or a new session. Unsupported browsers and empty messages have disabled buttons. Browser errors/stalls show
a notification without retrying. Browser voices may use network services; local synthesis and audible output cannot
be guaranteed. Text preparation is kept separate from playback for a future speech-ready summarization flow; no
summarization or transcription is implemented in the read-aloud flow.

## Dictation

In Chat, batch **🎤 Dictation** appears in the right-hand settings panel immediately after Live dictation,
only with **DEBUG** enabled and for an initialized Operator whose configured agent catalog contains the exact ID
`Transcriber-Gemma4` and whose server advertises both `blobs.upload` and `agents.invoke`. No chat agent needs to be selected.
This catalog check does not prove endpoint/model audio compatibility; normal server configuration/provider checks
still apply. Configure an audio-capable `Transcriber-Gemma4` with transcription instructions; use explicit empty capability
allowlists for tools/skills if you want transcription only. There is no web-specific voice RPC.

Microphone capture requires **HTTPS or localhost**, microphone permission, Web Audio and AudioWorklet support.
Unsupported browsers show a disabled control with an explanation. Nothing requests microphone access until a click.
The first click requests access and starts recording; **Stop** finishes capture and transcribes it. **Discard**
stops/releases the microphone without uploading. Permission/setup and worklet completion have deadlines;
late permission grants after cancellation are immediately released. Tracks close after capture, not after inference.

The elapsed timer highlights the last five seconds. At **30 seconds**, recording stops automatically, a visible
notification announces the limit, and transcription starts once. There is no beep or automatic restart. Repeat with a
new explicit click. Starting capture stops browser speech; Read buttons are disabled only while microphone capture is
active to avoid recording synthesized speech.
Send/new conversation/reconnect are blocked during dictation, while the draft stays editable.
Leaving Chat, switching conversations, page exit/freeze or disconnect discards capture and prevents stale results from changing any draft.

The resampler/WAV encoder (`vite/audio-core.js`), browser adapters (`vite/browser-audio.js`) and AudioWorklet
(`vite/capture-worklet.js`) live in this project. One bounded mono 16 kHz PCM16 WAV (at most 960044 bytes) is uploaded through ordinary
`blobs.upload` commands, all keyed by the recording's `BlobId` (Begin echoes it; no separate upload ID);
a normal `agents.invoke` message to `Transcriber-Gemma4` is submitted while chunks are arriving.
Chunks are sequential and acknowledgements are checked; invocation has no ordinary read deadline. Transfers never
replay across reconnect and never create/submit a chat session. The server persists audio, input and final response
through the generic APIs; those messages appear in the conversation graph, not as a new conversation.

The transcript replaces the selection/inserts at the cursor remembered before clicking Dictation. If the draft was edited
in the meantime or no usable cursor exists, it appends to the latest originating draft instead. Nothing is sent to a
chat agent automatically. **Discard** during upload/transcription ignores the result and best-effort aborts an
unfinished upload; it **does not cancel agent execution or delete already stored recordings/messages**. Work may still
finish after discard/disconnect. Errors retain draft text and never retry; inspect saved messages before a manual retry
when the outcome is uncertain. Browser buffers live in memory only, with no storage APIs or inline audio in logs.

Checks: `npm --prefix web-harness/vite test`, `sbt ';webHarness/testOnly *;webHarness/fastLinkJS'`, and production linking/bundling.
Recorder tests mock permission, deadlines and device lifecycle; Scala.js tests cover transfer ordering/bounds,
acknowledgements, configured-agent gating, stale responses and cursor-safe draft updates. Browser smoke checks used
the production AudioWorklet under the server CSP with a synthetic MediaStream and mocked RPC responses, including
limit/discard/navigation behavior. These are **not real microphone, OS permission or remote provider evidence**.
Manual acceptance still requires an actual audio-capable Transcriber and microphone: grant/deny permission, speak,
stop/discard, reach the limit, edit the draft while waiting, navigate/disconnect, and verify actual transcript quality.

## Login and chat

Configure `users.<username>.secretHash` in the private server YAML/JSON and sign in with the username/password form.
Generate the stored PBKDF2 hash using the [authentication guide](../server/README-SERVER.md#web-authentication).
No application views or WebSocket mount before login/session restoration succeeds. Credentials are sent only in the
same-origin HTTP login body, never saved in browser persistence or URLs. An HttpOnly, SameSite cookie restores the
session on reload. The toolbar shows the server-authenticated username as a label, not an editable identity claim.
**Log out** revokes the session, closes sockets and returns to login; log out to switch accounts. Sessions expire after
eight hours or server restart. A closed socket rechecks the session and returns to login if it has expired.

`#/chat` acts as `user-<username>`; voice/scalamode act as `web-user-<username>` on the same authenticated connection.
Reconnect refreshes connection state without changing identity. Existing pending-work guards still apply.
All accounts have Operator privileges, not per-user resource isolation. Use HTTPS for remote access, strong unique
login secrets and trusted operators. See [server authentication](../server/README-SERVER.md#web-authentication) for
plaintext-storage implications, endpoints, expiry, CSRF and Host/Origin-preserving proxies. Vite proxies `/auth` along
with `/rpc` and SDLC to keep local development same-origin without an allow-all exception.

Choose an agent in the shared toolbar from the configured IDs advertised by `initialize` (not the mixed runtime
registry in Agents). Send behavior and shortcuts are defined in the [client controls guide](../docs/CLIENT_CONTROLS.md#website-keys).
A blocked send attempt shows a small temporary notification (also logged to the browser console); with text but no
agent, a warning appears beside the disabled Send button. Failures also notify, while important recovery instructions
remain in the conversation. Use **×** to dismiss an individual notification immediately. Otherwise it expires after
five seconds. Focusing the dismiss button pauses expiry; leaving it restarts the timer. Notifications never retry requests.

Chat allocates an ID locally and establishes a read-only session-scoped
`events.subscribe` before Send is enabled. A missing-session subscription waits without creating anything.
The first Send issues one `turn.submit` with `New(Some(id))`; later turns use Existing and the newest canonical head.
**New conversation** opens the local draft, preserving any unsent text and agent selection when returning from another
session or view. With no existing draft, it prepares one with an automatically allocated ID.
Independent conversations can run concurrently: a running turn blocks Send/Continue/Regenerate only for its source session,
not another session or **New conversation**. Each turn keeps its own captured request, elapsed timer, completion destination
and recovery state; out-of-order replies do not clear another session's wait or draft. The server still rejects overlapping
writes to the same session, including from other clients.
No empty remote session or separate create request is sent. Choose an existing session, including a REPL session, in the sidebar to
resume it in Chat, except on **Conversation graph**: there it focuses/highlights the published session path and opens
its inspector without changing Chat state or route. Graph selection is shared with canvas/search session selection and
starts unselected on each mount. **New conversation** always opens Chat. On narrow screens, **Menu**
expands navigation and conversations; selecting a graph session closes it. Agent changes
and resumes reset the next provider continuation without clearing history or drafts.

On servers advertising `turn.generate`, eligible Chat messages have a **↻** button just before **Read**. It opens a card with **Close**, an agent selector and a confirmation button. Selecting an agent here does not change the composer. **Close**, Escape or a click outside dismisses the card without sending a request.

- **Retry** after a known failure and **Continue** after reopening an unfinished conversation both run the agent in the same session. They use the saved prompt or completed tool results, not the composer text. An incomplete tool batch cannot be continued. The inline error clears when you start another attempt; it never becomes a message sent to the agent.
- **Regenerate** opens a new conversation at the user prompt that produced the selected final answer, even for an older turn. The original conversation stays intact. Chat follows the new conversation even if generation fails there, unless you switched away. Progress commentary never gets this action. Older replies without a phase can qualify if they end a user turn, ignoring trailing reasoning. The server verifies the saved history before running the agent.

These actions never resend the user prompt as a new message. A new agent run can still request tools and does not undo past side effects. See [manual generation](../server/PROTOCOL.md#manual-generation-from-saved-history).

Saved history contains only real server-issued message IDs and timestamps. A local grey `message message-fake` card
at the end of the transcript shows waiting/recovery status and conversation notices; it is never saved or counted
in usage totals. The bottom usage line in the running conversation shows which agent is working and the elapsed time
since submission (not provider compute time), even when token usage is hidden. Switching to another conversation hides
the timer; returning or reconnecting does not restart it. The timer disappears when the request resolves. The sidebar
marks the originating conversation **Running** or **Recovering**, beside **New conversation** until its own row is available.
During recovery, this single status card shows the latest connection/recovery notice, including
reconnection progress, without duplication. Terminal errors remain inside this card for review after the pending turn
resolves. No conversation notice is rendered separately near the input.
The composer has a screen-reader-only Message label and a circular up-arrow Send button to the right of the text area.
The message box grows up to six lines on phones (up to 700 px wide) and ten lines on desktop before scrolling.
Drag the top grip to resize, including above the phone keyboard, or focus it and use Up/Down. Sending or switching
conversations restores automatic sizing. On phones, swipe the grip up to show token usage or down to hide it; tap
or press Enter on the grip to toggle usage without resizing. The choice lasts across conversations until reload.
Desktop always shows usage; clicking the grip expands or collapses the editor.

Send itself creates no prompt bubble:
it captures the author, agent, parent and draft once, clears the composer, and leaves the next draft editable.
Server observations appear immediately as **Pending publication**; canonical confirmations promote them
by ID. Object-only storage confirmations keep those observations visible as provisional publication until canonical
session ancestry confirms them; pointer outcomes prune conflicting branches, and uncertainty clears the bounded overlay.
Prompt, tool calls, tool outputs and assistant replies can appear while execution is still blocked, before the
terminal RPC response. This is message-checkpoint push, not token streaming or an execution cancellation API.
Canonical head ancestry and revisions determine history, including shared ancestry and rebases. Provenance routes
provisional observations but does not establish exclusive ownership or a successful session-head update. Stored
sessionless branches never become canonical Chat history merely because their objects were confirmed.
Terminal responses resolve busy/error/draft bookkeeping without replacing newer event-driven history.
A successful response whose head has not reached canonical history, or which leaves provisional publication cards, gates
the next Send and obtains one fresh scoped baseline when that conversation is eligible. This also removes unpublished
observations after a failed CAS that retained the old head, and reconciles competing/rebased heads without waiting forever
for a displaced terminal head. Failed/unknown outcomes clear provisional cards and retain confirmed history.
There is no automatic authoring retry. Dictation uses the independent upload/invoke path above.
Turn submission has no read deadline; ordinary reads and diagnostics remain bounded. Pending turns and
per-conversation drafts live at application root and survive tab/session navigation, but not page reloads.
New messages, including pending cards, follow the scroll position only when near the bottom.

When `sessions.activity` is advertised, one application-owned metadata-only subscription opts into authoritative
session activity. A fresh revisioned baseline covers opening a session mid-turn; activity updates cover admission
through release, not just tool work or message publication. Chat/Graph show Running and gate Send,
Continue/Regenerate and conflicting head edits for the affected sessions, including regeneration's reserved destination.
Other idle sessions and New conversation remain usable. This feed stays active when Graph Live is paused or Chat
is unmounted; it consumes one of the connection's eight bounded subscription slots. Unknown activity waits for a new
baseline rather than assuming idle. Read-only resubscription is attempted once after a feed error; Reload history,
Reload conversations or Reconnect can recover after exhaustion. Disconnect/restart clears the old observation.
Observed activity is not a locally pending request: it never creates recovery ownership, completion navigation,
authoring replay or Auto-read. Older servers and non-opted-in subscribers retain their previous behavior; server Busy
admission remains authoritative for all clients.
The synthetic `vite/e2e/session-activity.spec.js` exercises independent browser contexts, admission observed live or
from a mid-turn baseline, success/failure, reconnect/restart, and Graph authoring while Live is paused. Run it with
`npm --prefix web-harness/vite run test:recovery -- session-activity.spec.js`; no configured providers or user sessions
are accessed. Server submission tests separately cover real independent WebSocket connections and regeneration's
source/destination reservations.

Failures preserve your next draft. A known accepted prompt is not copied back into the composer. On a generation-capable
server, Chat refreshes saved history before enabling Retry. Unknown outcomes require explicit review. A rejected first
submission retains a local draft without inventing a remote session.
When the server advertises `turn.recover`, each submission or generation captures a UUID `recoveryId` before execution. If its reply is lost,
Chat retains every pending submission and draft, reconnects and reads each interrupted turn's status independently every two seconds.
Running keeps Send blocked only in that conversation and follows saved progress. One completed recovery never cancels another turn's polling.
Succeeded clears that conversation's pending wait and requires a fresh canonical history baseline before Send;
recovered replies never trigger Auto-read. A recovered failed submission requires explicit review of refreshed history. For a recovered generation, Chat uses the returned destination ID to load its saved transcript. Recovery reads stop on disconnect/logout and stale callbacks cannot restart them.
Status is authenticated-user-scoped, process-local and bounded to 256 active/retained submissions. Active records never
evict; terminal records expire 15 minutes after completion. Full capacity rejects tracked submissions before execution.
The server retains status and an optional generation destination, not provider output or a replayable terminal response. Server change, absent/expired status, three
consecutive recovery-read failures, and older servers without this capability fall back to unknown-outcome history review.
Unknown first-submit results block another send: inspect/resume the saved conversation before manually resending. A
status-unavailable turn **may still be running**. Reconnect/status lookup never resends `turn.submit`, `turn.generate`, branches, tools or audio. The client also exposes `diagnostics.request` through
the shared protocol DTOs; a diagnostics UI is intentionally deferred.

Validation: `sbt ';webHarness/testOnly *;webHarness/compile;webHarness/fastLinkJS'`; production: `sbt 'webHarness/fullLinkJS'` then
`npm --prefix web-harness/vite run build`. Browser-adapter tests use the existing fake WebSocket seam; chat transition tests
use a controlled execution context and event-driven fake-socket requests (no test polling). They cover subscription-before-Send,
real pending/confirmed IDs, intermediate execution checkpoints, canonical revisions/rebases, sessionless branch exclusions,
terminal/push deduplication, independent-session concurrency with out-of-order completion, draft retention, scoped cancellation,
route/sidebar freeze and independent unknown-outcome recovery.
`npm --prefix web-harness/vite run test:recovery` (after `sbt 'webHarness/fastLinkJS'`) runs a synthetic Chromium
regression for running/succeeded/failed/unknown recovery, one-submit-only, close diagnostics and draft retention during
an auth-check network failure. It starts its own Vite on loopback port 5188 and mocks all auth/RPC, with no live provider
or existing server accessed. Install Playwright Chromium or set `YALLMO_TEST_CHROMIUM_EXECUTABLE`.
`ChatSessionFeedSuite` covers bounded bootstrap/pending buffers, stream gaps/identity, ancestry failures and one read-only recovery. Manual smoke check: verify the default identity, edit a name and Reconnect, send to a configured agent, switch views
while waiting, resume a REPL session, change agents, and verify narrow-screen sidebar and scroll behavior.

Upload staging is storage-owned: the wire still uses the caller-created BlobId for Begin/Append/Complete/Abort.
Only the connection that began an upload can control it; disconnect aborts unfinished uploads. Accepted chunks refresh
10-second idle expiry but never the 60-second absolute lifetime. Keep using a fresh BlobId when retrying after failure.
Invocation waits only for known active dependencies with a bounded server read timeout; completed reads remain immediate.

## Additive live dictation

When a streaming transcription agent is configured, **Live dictation** follows **Read aloud** in the settings panel.
The compact language picker offers EN, PT-PT, and AUTO. Click Live dictation to start, and click
it again to stop/finalize; the pressed state indicates an active workflow while its label/width remain stable. Language
changes are disabled during recording/finalization. Start can reject unsupported options on the actual engine. There
is no capabilities preflight or multilingual vocabulary-hint input. The existing batch **Dictation** (WAV upload +
Transcriber invocation) control lives beside Live dictation in settings, visible only in DEBUG mode; its stop/discard shortcuts are unchanged.

Preview appears in a floating panel below the live button, right-aligned and extending left on desktop. It has a stable
26 rem maximum width and 16 rem height (viewport-clamped), with scrolling instead of resizing as text changes. On mobile
it aligns to the toolbar group's right edge to stay within the viewport. The panel remains available after completion;
its close button only hides the preview, never stops the microphone. The small caret beside Live dictation reopens or
hides it independently. If several streaming agents exist, choose one in the preview before recording; its defaults
apply to that recording. The main toggle stops capture, and Cancel is available inside the open preview. Cursor capture
remains owned by the mounted Chat view, not by the toolbar.

`LiveVoiceModel` keeps finalized segments/current partial in Laminar state. The new `streaming-capture-worklet.js`
uses the verified stateful, anti-aliased mono resampler in sink mode, retaining filter history plus a 100 ms chunk,
not a whole recording. Up to ten outstanding chunks (about one second) are allowed. `LiveAudioClient` sends one append
at a time and validates acknowledgements. Overflow/connection failure stops explicitly without sample dropping or replay.
Stop closes microphone tracks immediately, flushes the final short chunk and waits for admission before Finish.
Cancel, denied/late permission, unplug, pagehide/freeze, navigation, logout and disconnect release capture resources;
stale callbacks cannot start another recording. Legacy and live microphones are mutually exclusive and TTS is paused.

Preview is not durable chat history. A successful transcript uses the originating conversation/draft/cursor/version
rules: insert at the still-valid range, otherwise append to the latest originating draft without overwriting edits.
Nothing is sent automatically. A failed run retains finalized preview text for explicit manual recovery. After
**Persisting**, discarding the UI result cannot promise deletion of audio already entering storage commit.

Run `npm --prefix web-harness/vite test`, `sbt 'webHarness/test'` and `sbt 'webHarness/fastLinkJS'` for the browser model,
DSP, actual-worklet-code and mocked device lifecycle checks. These do **not** establish native microphone permission or full browser→RPC→engine acceptance on their own.
The follow-up real-browser run below exercises the reachable host engine; SBX-local image build/inspection remains
separate. No operator-side Python verification script is needed.


A completed transcript can report **uncertain audio publication**. It is still inserted safely, but retention may finish
later; no retry or deletion promise is made. The server keeps a bounded application-owned commit and stable BlobId for
read-only reconciliation, even after the browser connection is gone. This differs from a definite pre-commit failure.

### Opt-in real-browser live integration harness

`npm run test:live-audio` (from `web-harness/vite`) runs the pinned Playwright harness in
`e2e/live-audio.spec.js`. It uses a **real Chromium AudioContext/AudioWorklet/DSP**, synthetic prerecorded microphone
MediaStreams, the real authenticated `/rpc`, the configured provider and an already-running engine. It also executes a
chat turn and orchestration subscription on a second authenticated connection, verifies partials before Finish,
completed-draft insertion without auto-send, byte-exact retained WAV, immediate track cleanup and pre-commit cancel.
There are no mocked RPC responses or fake recognition in this harness. The follow-up run against
`ws://host.docker.internal:6006/stream` passed all five scenarios using rebuilt production Yallmo assets/JARs after
the agent-owned transcription change. The fifth scenario selects a second agent and verifies its Portuguese default
and disabled audio retention independently of the first agent.
Settings checks cover Read aloud/Live dictation order, fixed preview dimensions during text updates/finalization, mobile
viewport fit, and hiding/reopening the panel without interrupting recording.
Recognition was real; concurrent chat used an isolated deterministic OAI backend. This does not establish actual chat
model quality, Mac microphone behavior, or independent inspection of the host container. `--list` alone remains only discovery.

Use an isolated test server/storage with `agents.<streaming-agent>.config.persistAudio: true`, the default multilingual engine and a
working configured text agent. Start/build these explicitly using the deployment guides; the harness does not launch,
replace, fake or download a model/container. Supply these environment variables through private process configuration:

- `YALLMO_LIVE_AUDIO_URL`: server or Vite origin (e.g. `http://127.0.0.1:5173`).
- `YALLMO_SHERPA_READY_URL`: actual engine readiness URL for the observed topology.
- `YALLMO_LIVE_USERNAME`, `YALLMO_LIVE_PASSWORD`: isolated test Operator account.
- `YALLMO_LIVE_CHAT_AGENT`: configured working text agent ID.
- Optional `YALLMO_LIVE_TRANSCRIBER`: streaming agent ID; the harness defaults to `Transcriber-SherpaOnnx`.
- Optional `YALLMO_LIVE_SECOND_TRANSCRIBER`: a second streaming agent with `language: pt-PT` and `persistAudio: false`.
  Enables the fifth scenario; otherwise that scenario is skipped. With multiple streaming agents, the harness explicitly
  selects the primary agent before recording.
- `YALLMO_LIVE_EN_WAV`, `YALLMO_LIVE_PT_WAV`: absolute English/Portuguese prerecorded WAV paths.
- Optional `YALLMO_LIVE_CHROMIUM_EXECUTABLE`: absolute path to an already-installed Chromium executable. Otherwise
  Playwright uses its pinned downloaded browser. The follow-up SBX run used the installed ARM64 Chromium revision 1255.

The synthetic source includes one second of leading silence. Tests require a nonempty partial and play the whole
fixture before Finish, so an empty early recognition update cannot prematurely end the test.

```sh
npm --prefix web-harness/vite ci
# Inside the permitted SBX/browser-test environment, not an operator-side Python setup:
cd web-harness/vite
npx playwright install chromium
npm run test:live-audio -- --list # discovery only
npm run test:live-audio
```

The test runner disables traces, screenshots, videos and Playwright's automatic DOM error-context snapshots; assertions
avoid printing audio/transcripts/secrets. Do not enable PWDEBUG/payload debug logging. Any transient runner files go
under the system temporary directory, not the repository. Credentials are supplied to same-origin authentication, not
URLs or build layers. The fixtures loop only in the synthetic input harness; production audio is never replayed.
Real OS microphone permission/device behavior remains a separate manual check. Record actual image/container identity,
architecture, model/readiness, resource measurements and pacing when executing the outstanding container gate.
