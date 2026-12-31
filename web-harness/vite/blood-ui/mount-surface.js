import { A11Y_ACT, A11Y_FLAG, EV } from './upstream/abi.js';
import { canvasRenderer } from './upstream/render.js';
import { keyCode, semantics } from './upstream/semantics.js';
import { MAX_EDIT_UNITS } from './frame-limits.js';
import './surface.css';

const MAX_PENDING_EVENTS = 64;
const STEP_TIMEOUT_MS = 1500;
const MAX_DEADLINE_DELAY_MS = 2_147_483_647;
const i32 = n => Math.max(-2147483648, Math.min(2147483647, Math.round(n)));

export function mountSurface(container, bytes, ready, fail, stop) {
  const doc = container.ownerDocument;
  const surface = doc.createElement('div');
  surface.className = 'blood-ui-surface';
  surface.role = 'group';
  surface.ariaLabel = 'Blood UI application';
  surface.tabIndex = -1;
  const canvases = Array.from({ length: 4 }, () => {
    const canvas = doc.createElement('canvas');
    canvas.ariaHidden = 'true';
    return canvas;
  });
  const [shapes, labels, overlayShapes, overlayLabels] = canvases;
  const [shapeInk, baseInk, overlayShapeInk, overlayInk] = canvases.map(canvas => canvas.getContext('2d'));
  if (!shapeInk || !baseInk || !overlayShapeInk || !overlayInk) throw new Error('Canvas 2D is unavailable');
  const draw = canvasRenderer(shapeInk, overlayShapeInk);
  const [access, overlayAccess] = [doc.createElement('div'), doc.createElement('div')];
  for (const layer of [access, overlayAccess]) {
    layer.className = 'blood-ui-access';
    layer.translate = false;
  }
  surface.append(shapes, labels, access, overlayShapes, overlayLabels, overlayAccess);

  const listeners = new AbortController();
  const on = (target, type, listener, opts) => target.addEventListener(type, listener, { ...opts, signal: listeners.signal });
  const motion = matchMedia('(prefers-reduced-motion: reduce)');
  const queue = [];
  let worker, inFlight, observer, sync, lastFrame, previousEdit;
  let dead = false, pointer = null, pointerMode = false, focusEpoch = 0;
  let width = 0, height = 0, scale = 1, serial = 0, raf = 0, wakeTimer = 0, watchdog = 0;

  function cancelWakeup() {
    cancelAnimationFrame(raf);
    clearTimeout(wakeTimer);
    raf = wakeTimer = 0;
  }

  function cancelPointer() {
    if (pointer === null) return;
    const id = pointer;
    pointer = null;
    if (surface.hasPointerCapture?.(id)) surface.releasePointerCapture(id);
  }

  function teardown() {
    if (dead) return;
    dead = true;
    bytes = null;
    queue.length = 0;
    inFlight = lastFrame = previousEdit = null;
    clearTimeout(watchdog);
    cancelWakeup();
    worker?.terminate(); // Do not call guest cleanup: it can hang just like any other export.
    worker = null;
    observer?.disconnect();
    listeners.abort();
    cancelPointer();
    sync?.destroy();
    surface.remove();
  }

  function enqueue(kind, args, event = 0) {
    if (dead || !worker) return;
    const request = { kind, args, event, focusEpoch, pointerMode };
    const last = queue.at(-1);
    if ((event === EV.move || event === EV.resize) && last?.event === event) {
      queue[queue.length - 1] = request;
    } else if (queue.length < MAX_PENDING_EVENTS) {
      queue.push(request);
    } else if (event !== EV.move) {
      fail(new Error('Blood UI input queue exceeded its limit'));
      return;
    }
    cancelWakeup();
    pump();
  }

  function send(event = 0, mods = 0, a = 0, b = 0) {
    if (event === EV.key) pointerMode = false;
    if ((event === EV.a11yAction && mods === A11Y_ACT.focus) || event === EV.down) focusEpoch++;
    enqueue('step', [performance.now(), event, mods, a, b], event);
  }

  function commit(id, op, anchor, caret, text, basis, follow) {
    if (text.length > MAX_EDIT_UNITS) return;
    enqueue('edit', [performance.now(), id, op, anchor, caret, text, basis, follow]);
  }

  function pump() {
    if (dead || inFlight || !queue.length) return;
    const request = queue.shift();
    inFlight = request;
    const id = request.id = ++serial;
    let args = request.args;
    if (request.kind === 'edit') {
      const [now, field, op, anchor, caret, text, basis, follow] = args;
      // Consecutive typing events can arrive before the first edit is reflected in the DOM.
      // Follow the acknowledged caret only for the same captured revision/range. Explicit
      // selections and IME splices keep their original byte ranges and conflict checks.
      if (follow && lastFrame?.focus === field && previousEdit?.field === field && previousEdit.basis === basis
          && previousEdit.anchor === anchor && previousEdit.caret === caret && lastFrame.focusRev === previousEdit.revision) {
        args = [now, field, op, ...lastFrame.selection, text, lastFrame.focusRev];
      } else {
        args = args.slice(0, 7);
      }
      request.edit = { field, anchor, caret, basis };
    }
    try {
      const transfer = request.kind === 'open' ? [args[0].buffer] : [];
      worker.postMessage({ id, kind: request.kind, args }, transfer);
      request.args = null;
      if (request.kind !== 'open') {
        watchdog = setTimeout(() => fail(new Error('Blood UI frame timed out')), STEP_TIMEOUT_MS);
      }
    } catch (error) {
      fail(error);
    }
  }

  function receive({ data }) {
    const request = inFlight;
    if (dead || !request || data?.id !== request.id) return;
    clearTimeout(watchdog);
    if (typeof data.error === 'string') { fail(new Error(data.error)); return; }
    const frame = data.frame;
    try {
      if (frame.quit) { stop(); return; }
      lastFrame = frame;
      if (request.edit) previousEdit = { ...request.edit, revision: frame.focusRev };
      // Native Tab/blur and newer clicks must not be undone by late guest focus decisions.
      if (request.focusEpoch === focusEpoch) {
        frame.pointerFocus = request.pointerMode;
        draw(frame, width, height, scale, { baseInk, overlayInk });
        sync(frame, request.event === EV.down && surface.contains(doc.activeElement));
        surface.tabIndex = frame.controls.some(control => !(control.flags & A11Y_FLAG.disabled)) ? -1 : 0;
      }
      if (dead) return;
      if (request.kind === 'open') ready();
      inFlight = null;
      if (queue.length) pump();
      else if (frame.wakeup.kind === 'now') raf = requestAnimationFrame(() => { raf = 0; send(); });
      else if (frame.wakeup.kind === 'at') {
        const delay = Math.min(MAX_DEADLINE_DELAY_MS, frame.wakeup.deadline - performance.now());
        // A past deadline is still paced to the refresh rate, not a busy message loop.
        wakeTimer = setTimeout(() => {
          wakeTimer = 0;
          raf = requestAnimationFrame(() => { raf = 0; send(); });
        }, Math.max(0, delay));
      }
    } catch (error) {
      fail(error);
    }
  }

  function resize() {
    if (dead) return;
    const w = Math.min(1440, surface.clientWidth), h = Math.min(576, surface.clientHeight);
    if (!w || !h) return;
    const dpr = Math.min(2, devicePixelRatio || 1);
    if (w === width && h === height && dpr === scale) return;
    width = w;
    height = h;
    scale = dpr;
    for (const canvas of canvases) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    try {
      if (!worker) {
        worker = new Worker(new URL('./blood-ui-worker.js', import.meta.url), { type: 'module', name: 'Blood UI' });
        on(worker, 'message', receive);
        on(worker, 'messageerror', () => fail(new Error('Could not read Blood UI worker response')));
        on(worker, 'error', event => { event.preventDefault(); fail(new Error('Blood UI worker could not run')); });
        enqueue('open', [bytes, w, h, motion.matches, performance.now()]);
        bytes = null;
      } else {
        send(EV.resize, 0, w * 16, h * 16);
      }
    } catch (error) {
      fail(error);
    }
  }

  const point = e => {
    const box = surface.getBoundingClientRect();
    return [i32((e.clientX - box.left) * width * 16 / (box.width || 1)), i32((e.clientY - box.top) * height * 16 / (box.height || 1))];
  };
  const isInput = e => e.target instanceof HTMLInputElement;
  try {
    sync = semantics(access, overlayAccess, send, commit, () => pointerMode);
    on(surface, 'pointerdown', e => {
      if (pointer !== null || !e.isPrimary || e.button !== 0) return;
      pointerMode = true;
      if (isInput(e)) {
        send(EV.down, 0, ...point(e));
        send(EV.blur);
        return;
      }
      e.preventDefault();
      if (!surface.contains(doc.activeElement)) surface.focus({ preventScroll: true });
      pointer = e.pointerId;
      try { surface.setPointerCapture(pointer); } catch { /* Global up/cancel handles capture failure. */ }
      send(EV.down, 0, ...point(e));
    });
    on(surface, 'pointermove', e => {
      if (!isInput(e) && e.isPrimary && (pointer === null || e.pointerId === pointer)) send(EV.move, 0, ...point(e));
    });
    on(surface, 'pointerleave', () => { if (pointer === null) send(EV.move, 0, -16, -16); });
    on(window, 'pointerup', e => {
      if (e.pointerId !== pointer) return;
      cancelPointer();
      send(EV.up, 0, ...point(e));
    }, { capture: true });
    const cancel = e => {
      if (e.pointerId !== pointer) return;
      cancelPointer();
      send(EV.blur);
    };
    on(surface, 'lostpointercapture', cancel);
    on(window, 'pointercancel', cancel, { capture: true });
    on(window, 'blur', () => { focusEpoch++; cancelPointer(); send(EV.blur); });
    on(surface, 'wheel', e => {
      if (e.defaultPrevented || e.ctrlKey || e.metaKey || !lastFrame) return;
      const mult = e.deltaMode === 1 ? 24 : e.deltaMode === 2 ? height : 1;
      const x = i32(-e.deltaX * mult * 16), y = i32(-e.deltaY * mult * 16);
      if (!x && !y) return;
      // Async Wasm can't decide whether to cancel the native event. Only an independently
      // focused surface takes the wheel; unfocused previews don't impede page scrolling.
      if (!surface.contains(doc.activeElement)) return;
      e.preventDefault();
      send(EV.move, 0, ...point(e));
      send(EV.scroll, 0, x, y);
    }, { passive: false });
    on(surface, 'keydown', e => {
      if (e.defaultPrevented || e.ctrlKey || e.metaKey || e.altKey || e.isComposing || isInput(e)) return;
      if (e.key === 'PageDown' || e.key === 'PageUp') {
        if (e.shiftKey) return;
        e.preventDefault();
        send(EV.scroll, 0, 0, Math.round(height * (e.key === 'PageDown' ? -13.6 : 13.6)));
      } else if (e.target === surface) {
        const code = keyCode(e.key);
        if (!code) return;
        e.preventDefault();
        if (!e.repeat || e.key.startsWith('Arrow')) send(EV.key, e.shiftKey ? 2 : 0, code);
      }
    });
    observer = new ResizeObserver(resize);
    observer.observe(surface);
    on(window, 'resize', resize);
    container.append(surface);
    // ResizeObserver handles startup once attached and sized, outside this cleanup setup stack.
    return teardown;
  } catch (error) {
    teardown();
    throw error;
  }
}
