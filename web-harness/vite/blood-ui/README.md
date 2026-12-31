# Blood UI browser host (`blood-ui-v1`)

The Web Harness calls `window.YallmoBloodUI.mount(container, bytes, onError, onQuit)` after the viewer explicitly chooses **Run**. `onError` receives a string; optional `onQuit` reports a normal guest exit; the returned `.stop()` is immediate and idempotent, including before the runtime loads. The host also stops when the container is removed or the page is left.

The Canvas 2D host paints quads, strokes and text runs. Frames requesting triangle, icon, image or raw glyph planes fail explicitly rather than showing an incomplete interface.

The module must implement the pinned Blood 0.0.26 `ui.web.Surface` ABI v2 with no imports, a single unshared Wasm32 memory and the typed surface exports. The dedicated worker applies the 8 MiB module and 64 MiB linear-memory ceilings before executing the module. The main thread bounds pending input, watches startup and each frame, and terminates the worker on Stop, timeout or failure. Only capped frame data crosses back to the trusted renderer and real HTML accessibility controls. The app supplies neither JavaScript nor URLs. Vite emits a standalone `assets/blood-ui-worker-<hash>.js`; the packaged server grants Wasm compilation only to that asset and forbids its outbound connections.

`upstream/` is adapted from [Blood v0.0.26, commit `5e39bf1df33b6f948a10ad29dc8060682bf0233d`](https://github.com/anomalyco/blood/tree/5e39bf1df33b6f948a10ad29dc8060682bf0233d/pkg/ui/web/js), licensed under the [MIT license](../public/assets/blood-ui-LICENSE.txt). The Harness uses the pinned Canvas 2D renderer and HTML semantics/editor; the standalone preview entry point, WebGPU shader path and tooling controls are not used. Worker isolation and frame, input and rendering limits are Harness adaptations.

From `web-harness/vite`, use the pinned switches Wasm built from `docker/yallmo-sandbox/kit-blood/examples/preview/switches.blood` by the kit's `yallmo-blood wasm` command. Run:

```sh
YALLMO_TEST_CHROMIUM_EXECUTABLE=/path/to/chromium \
YALLMO_SWITCHES_WASM=/path/to/surface.wasm \
node --test blood-ui-runtime.test.js
```

Without the browser settings, `npm test` still covers Wasm contract validation. The browser test builds into a temporary directory, applies the packaged asset CSP, and uses the real switches module for input and focus tests.
