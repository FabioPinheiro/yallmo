# Graph Explorer: a lazy conversation graph in Blood/Wasm

## Restart here

**Current status:** Implemented and verified through 7.6a/b. The guarded, read-only `#/graph-explorer` route supports bounded session paging, same-canvas jumps to heads, parents, forks and branches, semantic zoom, and on-demand plaintext bodies. The 7.6a/b verification passed 73 focused Node tests and 11 Chromium recovery checks, plus independent packaged smoke checks on desktop WebGPU and narrow touch Canvas 2D. No restart, deployment, cutover, or new benchmarks were performed. Preserve the existing [Conversation graph](CONVERSATION_GRAPH.md) at `#/graph` and the Chat routes.

**Next:** 7.6 **Find** (design reviewed, not implemented) → 7.7 code/example cleanup gate → Phase 8 release QA. Read this status and the [remaining delivery checklist](#remaining-delivery-checklist) before editing. Earlier delivery evidence and benchmark figures are historical, not current instructions.

**Entry points:**

- UI and context loading: [`GraphExplorerView.scala`](../web-harness/src/main/scala/fmgp/yallmo/webharness/GraphExplorerView.scala), [`MessageRepository.scala`](../web-harness/src/main/scala/fmgp/yallmo/webharness/MessageRepository.scala), and [`navigation.js`](../web-harness/vite/graph-explorer/navigation.js).
- RPC and paging: [`OrchestratorRpc.scala`](../server/src/main/scala/fmgp/yallmo/server/OrchestratorRpc.scala) and [`MessagePageIndex.scala`](../core/shared/src/main/scala/fmgp/yallmo/orchestration/storage/MessagePageIndex.scala).
- Engine cleanup and verification: [`engine.js`](../web-harness/vite/graph-explorer/engine.js), [`blood/`](../web-harness/vite/graph-explorer/blood/), and the [Explorer README](../web-harness/vite/graph-explorer/README.md).

## Goal

Open a large store at the newest messages, explore a fork back to its origin, and inspect an individual tool result without downloading the whole graph or losing the place being inspected. Older data should improve the layout progressively, not reset it. Start read-only; browsing must not move session heads, run tools, submit prompts or change Chat drafts.

**First release includes multiple levels of detail.** A synthetic renderer, fixed-position view, or full-inventory download with client-side hiding alone does not meet the goal.

## What the first visit should feel like

1. Show the newest small page as soon as it arrives, including sessionless messages. Do not wait for session inventory, all ancestors, bodies or a settled layout. Draw unresolved parent edges as continuation markers, not roots.
2. Pan toward older history to request more, or choose a session to jump directly to its head and walk back. Expand a fork to fetch direct children. Always offer explicit loading controls and show when a view is partial, empty, stale or failed.
3. Keep the selected message, or the point under the cursor during zoom, fixed **on screen**. When older pages connect two apparently unrelated conversations, ease connected chains into lanes, with siblings near their fork. Do not zoom out or recenter on arrival. Only explicit navigation changes the focus.
4. Zoom out to see structure, expand just one group to examine the work inside it, then return to the same context. Selecting a message opens the existing safe inspector and fetches its body on demand. A filter change starts a bounded query, not an inventory subscription.

## Ownership: Blood draws the graph; Laminar owns the surrounding application

| Owner | First-release responsibility |
| --- | --- |
| Yallmo server | Authoritative objects, session pointers, indexed reads, access checks and page boundaries. |
| Shared Scala / Scala.js | Typed data, message meaning, group candidates, filter/query state, repository, requests, navigation history, inspector and accessible controls. |
| Blood/Wasm in a dedicated worker | Numeric topology, grouping, layout, convergence, camera, spatial queries, hit testing **and drawing**. Choose what to paint, geometry, style, text placement, order, clipping, navigation affordances and batching. |
| Worker-side browser bindings | Own the transferred `OffscreenCanvas` context. Schedule requested frames, provide browser font metrics and submit Blood’s batches to browser graphics APIs. No graph or styling decisions. |
| Main-thread adapter | Transfer the canvas once before acquiring any context. Forward input, resize, pixel ratio, theme and visibility changes. Return semantic actions to Laminar; do not paint the graph or relay geometry each frame. |

**First release: Option C inside the canvas, Option B outside it.** Blood draws the disclosures and decides targets, detail levels and enabled actions for **more detail**, **less detail**, **expand/collapse** and **focus**. Keyboard/HTML equivalents send the same intents. Keep filters, forms, inspector, accessibility and focus management in Laminar.

### Drawing path

Wasm cannot acquire a browser canvas context unaided. Use a worker-local WebGPU binding, not a second renderer on the page. The proof of concept uses bounded Blood-authored shape and label instance batches in Wasm memory. The worker owns the transferred canvas, draws indexed quads with WGSL, and uploads a reusable label atlas once. No per-node cross-thread calls, frame-sized pixel uploads, or round trips to the main thread during animation.

Feature-test canvas transfer and worker WebGPU context creation. If WebGPU is unavailable, the worker paints the same batches with Canvas 2D and reports the active backend. Replace the canvas before attempting a different context after a WebGPU canvas has already been claimed. If neither worker backend is available, show an explanation; the original Graph remains available. Do not silently fall back to main-thread drawing.

### Draft interface, not a fixed ABI

```text
Main thread → worker
  Attach(offscreenCanvas, moduleBytes, dimensions, deviceScale, theme)
  ApplyDelta(epoch, nodes, typed edges, group membership, boundaries, label changes)
  Resize(viewRevision, dimensions, deviceScale)   Visibility(hidden, reducedMotion)
  Input(viewRevision, pointer or gesture)         Navigate(action, target, anchor)

Inside worker only: Blood ↔ browser bindings
  Advance(elapsed, workBudget) → DrawBatch(offset, length, needsFrame) → OffscreenCanvas

Worker → Scala.js (on change, not every frame)
  Selection(epoch, target)   NavigationState(epoch, viewRevision, focus, detail, actions)
  NeedContext(epoch, boundary, direction, priority)   Error(reason)
```

Scala.js resolves Back to a saved semantic target and viewport, requesting the region again if evicted. Blood applies anchor corrections locally against the current viewport revision; a late result must never undo a fresh drag or zoom.

Keep full IDs, bodies and authorization in the host. Map stable message, group and session IDs to distinct numeric handles; never recycle a handle while a stale frame can reference it. Use versioned, bounded typed buffers, not per-node RPC or JSON per frame. Worker messages transfer owned buffers, not live Wasm memory. Coalesce obsolete viewport inputs and reject stale responses by query epoch/frame. Context hints never fetch by themselves. Stop frames at rest, while hidden and on unmount. Release the worker, callbacks, buffers and subscriptions when leaving.

Use a trusted, reproducibly built graph module, not a user-generated WASM App. Follow the [Blood browser host](../web-harness/vite/blood-ui/README.md) isolation precedent: standalone packaged worker, no network or child workers, host-provided bytes, bounded memory and time, no page-wide Wasm CSP relaxation. The graph ABI is distinct from `ui.web.Surface`. The proof of concept grants Wasm compilation to the hashed `assets/graph-layout-worker-<hash>.js` asset in `WebAssets.scala`, with the same network and nested worker restrictions as the Blood UI worker. Keep testing startup under the packaged policy, not just Vite (see [delivery evidence](#delivery-and-evidence)). For the first release, recover from worker failure with a clear retry and link to the original graph.

## One graph, several views

Messages stay individual. Grouping changes the view, never ancestry, identity, counts for billing, or what is sent to a model. Keep typed edges separate from nodes so future merge/reference edges need not be represented as a single parent. Today only show relationships backed by stored evidence. A session is a movable pointer, not a container owning every ancestor.

**Decision 3A — Hierarchy of semantic groups.** An overview shows user exchanges and their known counts; an exchange expands into activity groups and individual messages. Build compact activity runs from Chat's `ChatTranscript` rules, with tool pairs only when call ID, name and ancestry make the match unambiguous. A pair expands into its two original messages and true edges. Raw detail preserves exact parents, IDs and timestamps. Keep forks, partial boundaries, session pointers, selected messages and artifacts visible or discoverable. Explicit response membership may support a later group but does not prove parallel execution; server summaries and drill-down cursors for unloaded stretches are later work.

**Decision 3B — Local semantic zoom with manual overrides.** Use separate zoom-in and zoom-out thresholds to avoid flicker. Manual expansion applies locally and survives automatic zoom changes until reset. Keep the focused member visible or anchor its containing group. Expanding starts children near their group; collapsing returns them there. Build runs along verified parent links, not neighboring timestamps. Store each override against a stable member, not the current first message of the run. When older pages extend, merge or split runs, map overrides to the pieces containing those members; explicit expansion wins a conflict. Test prepending an older member to an expanded run. Respect reduced motion.

**Decision 3C — Titles, summaries and previews now.** Show short titles and summaries for groups and plain-text previews for messages. Eventual full Markdown and code come from on-demand, message-specific data, not the graph pages.

Require scope-aware fork and head markers (or explicit unknowns) on graph headers. One visible child in a filtered or partial page does not prove a linear chain. At unknown boundaries stop aggregation or expose an unresolved attachment. Follow shared `ToolExchanges` rules including duplicate IDs, task boundaries and workspace compatibility; leave a pair unresolved where gaps prevent verification.

Never collapse away a fork, session head or cross-boundary link. Split the group or expose explicit boundary attachments. A non-contiguous call/result pair is a visual association, not permission to reorder the chain or synthesize ancestry. When pairing is ambiguous, show separate items. Distinguish unloaded, filtered, pending, confirmed missing and failed; do not infer execution success from a result's presence.

### Layout and responsiveness

Prefer straight conversation lanes, nearby fork branches and minimal displacement over a global force simulation. Discover topology independently of time order; equal or reversed timestamps are legal. Recompute affected lane targets, not all pairwise forces. Give existing nodes stability weights; use damped motion, a settling threshold and a frame budget. Preserve a semantic anchor by compensating the camera as its world position changes. If a target is deliberately filtered out, explain the focus change. Bound loaded working sets as well as visible rendering; preserve continuation markers when evicting cold regions.

## Data: newest first, then follow intent

The existing global graph subscription and the legacy ancestry scan are not the new read path. See [server protocol](../server/PROTOCOL.md). Proposed **read-only** requests over the existing authenticated RPC connection:

| Intent | Indexed access | Continuation |
| --- | --- | --- |
| Open / browse older | Descending `(timestamp, messageId)` including detached branches | Stable time/ID seek, not an offset |
| Go to a session | Metadata/head lookup, then direct parent lookup from that captured head | Next older immutable ID |
| Expand a fork | Parent → direct children ordered by time/ID | Seek within this parent |
| Filter by role, author/ID or forks | Apply before transmission, with indexed access or bounded scanning | Next unexamined candidate even after zero matches |
| Inspect | Existing `messages.read` via `MessageRepository` | Existing body chunk protocol |

Start with ~32 headers, then demand-driven pages. Enforce server caps on results, examined candidates and encoded bytes. Include scope, completeness and continuation; never treat an empty partial page as exhaustion. Limit speculative reads and concurrent requests; coalesce duplicates and drop stale results on filter, connection or route changes. A recent-time cursor is **not** a durable changes cursor: imports, old forks and moved heads require revalidation. Avoid a full transcript walk even for inventory counts or resolving a session head. Keep sessionless exploration independent of sidebar readiness.

**Release gate:** maintain time/ID and parent/child indexes on both storage backends, including detached writes. Provide bounded session-reference browsing and direct head lookup. Existing `StorageStore.listMessages` sorts the inventory, `StorageFS.listSessions` walks histories for counts and `sessions.state` loads a session; none are acceptable scan fallbacks. Measure cold index construction separately from per-page work. Check background/sidebar requests too.

**Shared data direction:** reuse the server's `model/shared` types and codecs in Scala.js wherever public and safe, rather than inventing a second lossy message model. Distinguish a lightweight header, a complete public message and a temporary numeric render record. Preserve typed tool identity, phase, artifact references and optional correlation where needed; never ship private provider continuation data, secrets or full payloads to draw a graph. Verify public round trips and explicit omissions before migrating existing clients.

Current `MessageSnapshot` already carries `toolCallId` and `toolName`. The optional `InferenceMetadata.turnId` belongs to only one generated message per response; it does not establish every member. Later, design explicit ordered response membership outside hashed message data, including replay/rebase semantics. Do not invent historical batches from timestamps, adjacency or one broad execution ID. Keep usage counted once. See [recorded usage](RECORDED_USAGE.md).

## Persistence: IndexedDB, staged after the first usable graph

Keep the application-owned `MessageRepository` as the shared read path. Start with bounded memory. Add asynchronous IndexedDB behind it for confirmed public headers and graph indexes; optionally cache complete bodies **only by explicit choice**. Keep bodies separate from metadata, and layout hints separate from both. Do not persist partial body chunks, pending events, credentials, private provider data or raw Wasm memory.

- Partition by authenticated account, access context, authoritative store and projection/schema version. Confirm access before displaying cached data. Until a durable store identity and invalidation contract exist, invalidate conservatively across server-instance changes. Initially use `initialize.identity`, access context and `serverInstanceId`, not a username or connection counter alone. Tag page admission and IndexedDB operations with a connection/account generation; check it before repository admission and cancel or fence obsolete writes. Test logout and account switching with reads and writes in flight. Clear on logout and prevent late writes from restoring old account data.
- Treat message identity and parentage as immutable within that context. Revalidate session heads, titles, child counts, coverage and optional outer metadata separately. Cache query coverage by normalized filter, region and server revision; a cached subset cannot establish completeness.
- Example: after browsing 2,400 headers and inspecting 48 bodies, reload only the cached viewport after authentication. Revalidate the newest page and relevant heads. Reuse matching confirmed records; fetch missing regions on demand. Only a future durable change cursor can justify requesting *just* the 17 new records. On a gap or expired cursor, revalidate bounded regions, not the whole graph.
- Store optional logical lane/position hints with a layout version. Evict cold entries under a byte budget; allow clearing local data. Quota failure, private mode, eviction or corruption must fall back to memory and server reads. Do not require SQLite, OPFS or a service worker for this design.

## Delivery and evidence

**Visual PoC evidence:** Chromium rendered visible graph pixels from the production-built frontend assets under a representative server CSP with mock auth/RPC, using software WebGPU (SwiftShader). Selecting the middle section left the latest section expanded; mode switching, reset and worker cleanup were checked. The Canvas 2D fallback also rendered. The system service built and the login form was visible. These are smoke checks, not hardware benchmarks or live-data validation.

**Iteration 2 evidence:** Focused Node tests exercise the actual Wasm module and worker paging: unresolved parents, late-ancestor reflow within 2 CSS pixels for tested anchors, preserved manual choices and zoom, complete-history and restart controls at the worker boundary, and idle scheduling. The Vite production build passes. This does not establish a general drift guarantee, scalability, or production readiness.

**Iteration 3 evidence:** An independent A/B run matched Wasm import/export descriptors, export arities, scene size, and 3,400 frame results (including bitwise shape/label batches) across Lisbon and Long in both motion settings.

**Iteration 4 evidence:** The [standalone Node benchmark](../web-harness/vite/graph-explorer/README.md#iteration-4-repeatable-node-benchmark) measures first admission/draw, all-page ingestion and settling, warmed settled pan, batch sizes, and Wasm memory at 1,000 / 10,000 / 100,000 synthetic messages. The max run keeps 25,000 four-message sections resident in the same Wasm engine. Focused tests cover offscreen endpoint crossings, stub/shadow clipping, non-truncating batches, and large-coordinate convergence and anchoring. Independent browser smoke checks cover unchanged fixtures on software WebGPU and Canvas 2D and the scaled scene on software WebGPU via a Playwright-only fixture override. These are not raw-node, browser frame-rate, GPU, or production results.

| Stage | Data and scope |
| --- | --- |
| Accepted visual PoC | Complete Lisbon fixture: topology in Blood plus labels in JavaScript, 11 sections and three session tips. Worker-owned WebGPU batching and Canvas 2D fallback. The full view remains available through **Show all** then **Reset**. |
| Iteration 2 — implemented for review | Defaults to the newest Lisbon page; controls load one older page, load all remaining pages, restart at newest, or switch fixtures. The 16-page long fixture contains 1,024 synthetic messages in 256 sections with reused labels. At this stage the ABI accepted up to 32 records per page and 512 sections; each record represents a pre-grouped section of 1–4 messages. No actual storage reads, filtering, on-demand inspection, or persistence. |
| Iteration 3 — verified | Split the Blood engine into cohesive source files within `explorer`, retaining the Wasm ABI and synthetic behavior. No worker/UI changes or scaling work in this iteration. |
| Iteration 4 — implemented and smoke-tested | Raised the engine bound to 25,000 resident sections, indexed settled viewport work in Blood, and sized draw buffers from actual batches. Node benchmark exercises deterministic branching, newest-first admission at all three scales. Preview fixtures, controls and server unchanged. |

**Iteration 5 — Individual-message prototype (not production approval):**

- [x] **5.1 Model:** immutable message records, typed parent relations and separate session tips.
- [x] **5.2 Fixture:** synthetic “Fix the build”, 25 messages across four pages with three tips, two exchange-end forks, a split exchange and interleaved calls.
- [x] **5.3 Pairing:** conservative call/result matching without changing ancestry.
- [x] **5.4 Projection prototype:** exchanges → adjacent call/result pairs → raw rows. Non-contiguous pairs show linked IDs in original message order; general activity runs are not implemented.
- [x] **5.5 Selection and overrides:** preservation tested for newest-first prepends with terminal-handle identity only, not for general split/merge.
- [x] **5.6 Interaction:** local zoom and overrides, row titles and summary counts, and a plain-text message preview with timestamp and parent/partner IDs. In **Hybrid**, use `▸` on a tool row to expand and `▾` on the call to fold; **Messages** shows raw rows. Click a row to inspect, use Escape or **Close** to dismiss, and click the same row to reopen.
- [ ] **5.7 Raw benchmark — skipped/deferred:** the user deferred all remaining benchmarks; no new large runs requested.
- [x] **5.8 Preview smoke check:** the parent smoke-tested Chromium at 1250×840 with SwiftShader WebGPU and 390×844 with Canvas 2D. Verified paging, fixture switching, row selection, closing/reopening and preview positioning. Awaiting user feedback; not production approval.

**Prototype seams:** The worker uses [`messages.js`](../web-harness/vite/graph-explorer/messages.js) and [`semantics.js`](../web-harness/vite/graph-explorer/semantics.js) to generate candidates from the fixture. [`blood/semantic.blood`](../web-harness/vite/graph-explorer/blood/semantic.blood) applies a bounded snapshot of 25 demo raw IDs with up to 8 per exchange. [`labels.js`](../web-harness/vite/graph-explorer/labels.js) supplies a static atlas. The prototype does not read real storage.

## Remaining delivery checklist

**6. First live read-only slice (approved).**

- [x] **6.1 Define the page contract.** Shared `messages.page` types specify a fixed global authorized scope over persisted public headers, including detached messages, capped at 32 with a 256 KiB encoded target. The timestamp/ID cursor is exclusive; no result cursor means exhaustion at query time. Unloaded parents and unknown forks or children do not imply roots or leaves.
- [x] **6.2 Index both server storage backends.** `Storage.pageMessages` seeks a shared descending timestamp/ID index, with no list or scan fallback. Both backends index appends and detached writes; filesystem open/reload indexes persisted records. Focused JVM tests cover ties, exclusive paging, detached messages and reopening.
- [x] **6.3 Expose a typed read RPC.** `messages.page` uses the initialized viewer scope, seeks at most `limit + 1` indexed candidates, and returns at most 32 public headers and 256 KiB including the cursor and envelope. No bodies are fetched eagerly.
- [x] **6.4 Wire the real Scala.js route.** The guarded route uses the shared in-memory `MessageRepository`; pages are scoped to the active route and access context, and stale replies are rejected. At the 6.4 checkpoint, all 66 Scala.js tests and `fastLinkJS` passed. Mocked-RPC Chromium covered entry, the then-present demo, empty results and retry, stale replies after navigation, activity suspension/restoration, and clearing and reloading once after a retryable `1011` disconnect.
- [x] **6.5 Feed the existing worker.** The live Blood/Wasm graph maps message IDs to stable in-memory handles, renders single-header cards, and caches atlas entries for visible labels. Indexed `messages.page` calls return at most 32 headers per page and load progressively to 512 by default. Explicit **Load all** can continue up to 25,000 handles, including unresolved parents; reaching capacity is visible. Confirmed events arrive through `events.subscribe` with messages-only scope `{kind:'messages'}` and an empty baseline. The live view has no synthetic UI, manual refresh, header, or footer; it keeps a small renderer status. **Fit view** frames the loaded graph; **Reset** restores the default view.
- [x] **6.6 Inspect and verify.** Selection reads plaintext on demand through the repository’s `messages.read`; reopening reuses the loaded body. No eager body load. The demo preview was removed; fixtures and benchmark live under [test-support/](../web-harness/vite/graph-explorer/test-support/).

**Phase 6 validation:** 32 RPC tests, 38 focused Node tests, the server build, and the bundle build passed. Mocked Chromium with 513 headers verified the 512-header default, explicit **Load all**, and a confirmed event updating the same canvas. An isolated loopback smoke test of the packaged app used a real filesystem store with 33 seeded messages: the newest detached message and its unloaded parent were visible on the first page, two pages loaded, and one body request followed explicit selection; reopening reused it. **Fit view** was checked on desktop SwiftShader WebGPU and narrow Canvas 2D. No restart or deployment was performed.

The slice uses server indexes and an in-memory repository, with no IndexedDB or raw Wasm persistence. Worker/Wasm has no database access or new storage imports.

**7. Lazy traversal and semantic detail (approved slice: 7.1–7.4).**

- [x] **7.1 Show current session heads.** `events.subscribe` with `{kind:'graph'}` has an empty baseline and delivers confirmed headers and session moves, including moves with no new message. `messages.page` with `graph: true` adds direct child counts and up to eight current session pointers per loaded head, with an overflow hint. Distinct purple session cards mark loaded heads; there is no session inventory, and sessions with unloaded or empty heads are absent.
- [x] **7.2 Disclose verified tool pairs.** Only adjacent call/result pairs verified by the server can become expandable pair cards. Clicking a raw message reads its plaintext body through `messages.read`; disclosures do not fetch bodies or change conversation state.
- [x] **7.3 Disclose bounded Agent activity.** Groups contain up to eight raw messages of thinking and verified tool pairs, with nested disclosure for pairs. Groups do not collapse across forks, session heads, or unknown graph boundaries. Worker-side JavaScript projects the live graph; Blood owns layout, level of detail, hit testing, geometry, and disclosure overrides.
- [x] **7.4 Load ancestry and branches on demand.** **Load older messages** walks ancestry from a `head`; **Load branches** pages direct children with a `parent`-scoped `before` cursor. Each click requests one page of up to 32 headers, with loading and retry states. The global 512-header default and explicit **Load all** are unchanged; capacity is 25,000 handles, including virtual handles.

**Phase 7.1–7.4 validation:** Passed 65 core storage tests (including the session index), 36 RPC tests, 44 Scala.js client tests, 50 focused Node tests (large cases excluded), and eight browser recovery checks, including a mocked 513-header graph with lazy-load cards and session activity. Server and bundle builds passed. An independent packaged smoke test used an isolated real filesystem store with a 10-message fixture: desktop Chromium with SwiftShader WebGPU and 390px Canvas 2D verified the session card, a standalone tool pair, Agent activity with reasoning and two tools, nested expansion, and one explicit tool-result body read. The startup race was fixed. No deployment, restart, or new benchmarks were performed.

**7.5 Broaden automatic levels of detail (approved and verified).**

- [x] **7.5.1 Project user exchanges.** From a leading user message, follow verified single-child ancestry through assistant messages, verified tool pairs, and thinking. Stop at a fork, session boundary, gap, or the next user message. Label an exchange with the short user message ID and counts of loaded messages and tools, not a generated title.
- [x] **7.5.2 Contract exchanges in Overview.** Show each exchange at its leading user message. Below 42% zoom, Overview and Hybrid use compact markers without labels, including markers for sessions and forks.
- [x] **7.5.3 Open detail locally in Hybrid.** The latest exchange is initially open. Zooming in with the wheel or a pinch targets detail at the pointer: one exchange at 85% or more, one section at 130% or more, and nested tool pairs within that section at 185% or more.
- [x] **7.5.4 Close with hysteresis.** On zoom-out, automatic exchange, section, and nested-pair detail close at 68%, 112%, and 162% or less, respectively. Neither automatic nor manual disclosure reads message bodies.
- [x] **7.5.5 Keep manual disclosure choices.** The left `+`/`−` on the leading user row toggles the exchange, as does `Shift+Enter` when focus is anywhere in it. The separate right control toggles an individual section. Manual choices persist across zoom, modes, appends, and regrouping until **Reset**.
- [x] **7.5.6 Preserve anchors and hit testing in motion.** Indexed layout motion converges while preserving the pointer or focused selection anchor. Only visible rows can be hit, and reduced motion is respected.

**Phase 7.5 validation:** Passed 66 focused Node tests (large cases excluded) and eight Chromium recovery checks. The Wasm build was byte-reproducible, and server and bundle builds passed. Independent packaged smoke checks used a 10-message fixture in an isolated filesystem store, once on desktop with SwiftShader WebGPU and animation and once at 390px with Canvas 2D and reduced motion. Both verified folding an exchange of nine messages and three tools, reopening via `Shift+Enter`, and local disclosure at 140% then 193% zoom. There were zero eager body reads and one read when a nested tool result was clicked. No deployment or new benchmarks were performed.

**7.6 Navigation and filters (7.6a/b approved and verified).**

- [x] **7.6a Jump to a session.** The Explorer’s left **Sessions** sidebar uses ID-ordered, bounded `sessions.page` requests of up to 32 pointers; **More sessions** loads the next page. It includes archived sessions and disables empty ones. Pointers update live without fetching the full Chat inventory or session histories. The latest click wins: jump to the current head on the same canvas, temporarily revealing a folded raw row without reading its body. If the head is not loaded, fetch one `messages.page` with `graph: true` and that `head`.
- [x] **7.6b Navigate from the current message.** **Parent** jumps to the direct parent, loading it with a `head` page if needed. **Previous fork** jumps to the nearest known ancestor fork. **Branches (n)** lists real direct children, up to 16 loaded choices per UI page; **Load branches** requests up to 32 indexed children per parent-scoped page.

**Phase 7.6a/b validation:** Passed 19 core tests, 38 RPC tests, 73 focused Node tests (large cases excluded), and 11 Chromium recovery checks, including delayed replies and live session updates. The Blood/Wasm build was reproducible; server and bundle builds passed. Independent packaged smoke checks used an isolated filesystem store on desktop SwiftShader WebGPU and 390px touch Canvas 2D. They verified session jumps, **Parent**, and **Branches**, with the canvas retained, the mobile drawer closed on selection, and no extra RPCs or body reads. No restart, deployment, or new benchmarks were performed.

**7.6 Find (design reviewed, not implemented).**

- [ ] Wire exact message ID **Go** to the existing same-canvas jump. If the ID is not loaded, fetch one bounded `messages.page` with `graph: true` and that `head` before jumping.
- [ ] Add an authorized, indexed server query for **Session**, **Author**, **Role**, and **Tool** filters, with a paginated cursor and a server-enforced query budget. Return only bounded header matches, without scanning the full inventory or reading bodies.
- [ ] Put **Find** next to **Fit view** and open a right-side panel or a bottom sheet on narrow screens. Show the ID field, **Go**, filter dropdowns, **Clear**, **Apply**, and bounded results. Only **Go** or explicitly choosing a match loads jump context and moves focus; editing or applying filters does not. Keep the **Sessions** sidebar for jumps.
- [ ] Test access enforcement, stale replies, cursor and budget bounds, no body reads, and no inventory scans. Verify that only explicit **Go** or match selection moves focus.

**7.7 Code and example cleanup (gate before Phase 8).**

- [ ] Audit `engine.js` consumers and the Blood entry points: legacy `apply_projection`, `apply_delta`, and live `apply_live_projection`. Trace initialization as well as updates; do not remove `apply_delta` or other startup code without proving what still uses it.
- [ ] Migrate meaningful regression coverage before deleting anything. Isolate or retire obsolete demos and examples, and fix stale documentation and build links.
- [ ] Keep the already isolated `test-support/{fixtures.js,messages.js,semantics.js,synthetic-history.js,benchmark.mjs}` out of production. Preserve historical benchmark figures; do not run new benchmarks for this milestone.
- [ ] Verify the checked-in Wasm against the Blood source, rerun the focused tests, and smoke-test the packaged app before starting release QA.

- [ ] **8. Finish release QA.** After the 7.7 gate, verify loading, empty and error states, retry and reconnect, keyboard and touch navigation, access enforcement, and regressions in the existing Graph and Chat. Validate the full flow end to end in the packaged app.

**Done when:** In the packaged app, an authorized user can open the newest real messages, browse older history and forks, jump to sessions, filter and change detail, and inspect a message body without losing their place, downloading the full store or changing conversation state. Existing Graph and Chat behavior stays unchanged.

**Out of scope for this milestone:** New benchmarks, IndexedDB or durable sync, full inline Markdown/code rendering, editing and cutover.
