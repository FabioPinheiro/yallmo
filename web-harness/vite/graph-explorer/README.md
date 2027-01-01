# Graph Explorer

The packaged app’s guarded `#/graph-explorer` route is read-only. The in-memory repository loads the newest headers progressively to 512 by default, up to 32 per indexed `messages.page` request. Explicit **Load all** can continue up to 25,000 handles, including virtual handles; the view reports the capacity limit. An unloaded parent is not a root. **Load older messages** walks ancestry from a `head`, one page of up to 32 headers per click, with loading and retry states.

`events.subscribe` with `{kind:'graph'}` starts with an empty baseline and receives confirmed headers and session updates. `messages.page` with `graph: true` adds direct child counts and up to eight current session pointers per loaded head, with an overflow hint. Purple cards distinguish loaded session heads from messages.

The left **Sessions** sidebar lists up to 32 pointers per ID-ordered `sessions.page` request; **More sessions** loads the next page. It includes archived sessions, disables empty sessions, and updates pointers live without fetching the full Chat inventory or session histories. The latest click wins: selecting a session jumps to its current head on the same canvas and temporarily reveals a folded raw row without reading its body. If the head is not loaded, the jump requests one `messages.page` with `graph: true` and that `head`. Picking a session closes the drawer on mobile.

From the current message, **Parent** jumps to its direct parent, fetching one `head` page if needed. **Previous fork** jumps to the nearest known ancestor fork. **Branches (n)** shows real direct children, with up to 16 loaded choices per UI page; **Load branches** fetches up to 32 indexed children per request using a `parent`-scoped `before` cursor, with loading and retry states.

An exchange starts at a user message and follows verified single-child ancestry through assistant messages, verified tool pairs, and thinking. It stops at a fork, session boundary, gap, or the next user message. The exchange label shows the short user message ID and loaded message and tool counts, not a generated title. **Agent activity** groups up to eight raw messages of thinking and verified tool pairs. Adjacent, server-verified tool pairs can be expanded into raw messages, including within Agent activity.

- **Overview** contracts each exchange to its leading user row.
- **Hybrid** initially opens the latest exchange. Zoom in with the wheel or a pinch to open detail at the pointer: one exchange at 85% or more, one section at 130% or more, and nested tool pairs within that section at 185% or more. On zoom-out, those automatic disclosures close at 68%, 112%, and 162% or less, respectively.
- **Messages** shows individual messages rather than grouped cards.

Below 42% zoom, Overview and Hybrid show compact markers without labels, including markers for sessions and forks.

Use the left `+`/`−` on the leading user row, or press `Shift+Enter` with focus anywhere inside the exchange, to toggle the exchange. Use the separate control on the right to toggle an individual section. Manual choices persist across zoom, modes, appends, and regrouping until **Reset**, which also restores the default view. **Fit view** frames the loaded graph. Layout changes keep the pointer or focused selection anchored, respect reduced motion, and only let visible rows be hit.

Disclosure never fetches a body. Click a raw message to read its plaintext with `messages.read`; reopening reuses the loaded body. There is no synthetic UI, manual refresh, header, or footer; a small status indicates the renderer.

The main thread transfers the canvas and same-origin Vite Wasm asset to a dedicated worker and receives semantic status, not frame geometry. Worker-side JavaScript projects the graph. Blood owns layout, level of detail, camera, hit testing, geometry, disclosure overrides, culling, and draw batches. The worker draws with WebGPU or falls back to Canvas 2D and caches atlas entries for visible labels.

## Next steps

Implemented and verified through 7.6a/b; no deployment. Next is 7.6 **Find** (reviewed, not implemented); the **Sessions** sidebar remains for jumps. Complete the 7.7 code/example cleanup gate before Phase 8 release QA. See the [current plan and checklist](../../../docs/GRAPH_EXPLORER_PLAN.md#restart-here).

## Historical smoke checks

Independent packaged smoke checks used isolated real filesystem stores on desktop SwiftShader WebGPU and 390px Canvas 2D. In 7.1–7.4 they covered session cards and nested disclosure. In 7.5 they covered exchange folding, keyboard reopening, and pointer-targeted detail (desktop animation and narrow reduced motion); only clicking a nested result read its body. In 7.6a/b they verified same-canvas session jumps, **Parent**, and **Branches**, narrow touch drawer closure, and no extra RPCs or body reads.

The standalone preview was removed. The Lisbon, Long, and Fix the build fixtures and historical benchmark are [test support only](test-support/). The Lisbon proof of concept was visually accepted. In iteration 5, Chromium smoke checks at 1250×840 (SwiftShader WebGPU) and 390×844 (Canvas 2D) covered fixture paging and switching, row selection, closing/reopening, and preview positioning. That evidence does not establish live grouping or release readiness.

## Blood source and Wasm build

The files in `blood/` share one package and namespace, `explorer`:

| File | Responsibility |
| --- | --- |
| `main.blood` | Wasm entry points, reset and frame orchestration, status output |
| `scene.blood` | Shared section records and scene state |
| `topology.blood` | Atomic delta validation and admission, ranks, forks and lanes |
| `semantic.blood` | Test-fixture semantic projection: bounded raw-message snapshots, stable IDs, row projection, local zoom and overrides |
| `layout.blood` | Detail choices, target geometry, convergence and anchor compensation |
| `camera.blood` | Viewport fitting, input, keyboard navigation and hit testing |
| `spatial.blood` | Settled rank/lane bounds hierarchy, viewport query and stable paint order |
| `render.blood` | Styles, final clipping and shape/text draw batches |

The repository ships a prebuilt `engine.wasm` so normal Vite builds do not need Blood. To regenerate it with Blood **0.0.26** and test the actual Wasm module and worker, run from `web-harness/vite`:

```sh
(cd graph-explorer/blood && blood build --target wasm32-unknown --emit cdylib --opt 2 -o ../engine.wasm)
node --test graph-explorer/*.test.js
```

To check reproducibility, build again with the same flags to a second output path and compare the two Wasm files with `cmp`.

## Iteration 4: historical Node benchmark

The [archived benchmark script](test-support/benchmark.mjs) measures grouped synthetic sections, not the live single-header view. It loads the checked-in `engine.wasm` through the same `createEngine` binding as the browser worker. It generates newest-first trunk/branch sections deterministically, exactly four synthetic messages per section, then admits **all sections concurrently into one scene** in batches of at most 32. No new benchmark runs are planned for this milestone.

A sample run on an Apple arm64 Linux sandbox, Node 26.15.1, 1280×840 simulated CSS-pixel viewport, Blood 0.0.26 (`engine.wasm`: 27,028 bytes):

| Synthetic messages / resident sections | Pages | First page / first draw batch (ms) | All-page admission (ms) | Post-admission settling (CPU ms / frames) | Warm pan CPU p50 / p95 (µs) |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1,000 / 250 | 8 | 0.075 / 0.033 | 0.19 | 0.21 / 60 | 1.6 / 3.3 |
| 10,000 / 2,500 | 79 | 0.060 / 0.016 | 2.54 | 1.62 / 73 | 1.5 / 3.4 |
| 100,000 / 25,000 | 782 | 0.017 / 0.009 | 170.13 | 15.58 / 85 | 1.2 / 1.5 |

- Stage timings are medians of three trials. Module instantiation and empty-scene setup are separate (sample medians 0.24–0.58 ms); file I/O and data generation are not timed. Complete admission includes the first page, then applies all older pages without intermediate draw calls, matching the worker's bulk-load path. Settling submits simulated 16 ms ticks without waiting for wall-clock animation; the timing is aggregate CPU work, not time until an animation ends in a browser.
- Pan samples are Node wall-clock time for `input` plus a settled `frame`, including Wasm, JS views and timer overhead. After 240 warmup frames per trial, 720 frames per trial follow the same repeating path up to 4,320 CSS pixels from the latest viewport, with lateral motion. These small numbers vary with timing overhead, JIT and machine load; they do not establish that larger graphs are faster. No GPU submission, presentation, browser main-thread activity, or storage/network time is included.
- The first draw emitted 146 shapes and 38 labels at each size. Panning emitted p50/p95/max **132/136/137 shapes** and **32/32/34 labels**, up to 6,084 output bytes in a frame on this trace. Wasm linear memory was **4,128,768 bytes (3.94 MiB)** at first batch, after ingestion and settlement, and at peak for all sizes in this run. That includes the fixed-capacity scene and Wasm runtime, but not JS heap, GPU buffers, browser memory, or the atlas. Large visible outputs can grow Wasm linear memory further.
- At rest Blood queries a rank/lane-ordered bounds hierarchy covering cards and connectors, preserving connector-before-card and handle draw order. Very wide edges or dense visible regions can increase the candidate count. During reflow it deliberately walks admitted records rather than trusting settled bounds. Admission still validates and rebuilds topology/targets on each changed page, so the bulk path can block a worker as sizes grow. This does not benchmark raw messages, hit testing, mode changes, near/far zoom, or a changing viewport size. It does not establish a frame-rate target or general scalability.
- An independent browser smoke check exercised Lisbon/Long on software WebGPU (SwiftShader) and Canvas 2D at 1250×820. With a Playwright-only fixture override, SwiftShader also painted the 25,000-section scene after Messages mode and zoom. This was a correctness smoke check, not a browser or GPU benchmark.
