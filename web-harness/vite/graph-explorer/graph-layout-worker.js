import { ACTION, createEngine } from './engine.js';
import { createLabelAtlas, liveMessageText, liveTitleText } from './labels.js';
import { createLiveProjection } from './live-projection.js';
import { createCanvas2D, prepareWebGPU } from './render.js';

let canvas, atlas, engine, renderer, size;
let visible = true;
let stopped = false;
let pending = null;
let needsFrame = false;
let previousFrame;
let lastStatus;
let pendingPreviewTap;
let pendingJump;
let navigationId = null;
let branchOffset = 0;
const projection = createLiveProjection();
const pendingAppends = [];
const pendingInputs = [];
const loadAttempts = new Map();
let appliedLoads;
let projectionDirty = true;
let hasProjectedContent = false;
let repaint = false;
let nextLoadRequest = 0;
const requestFrame = typeof self.requestAnimationFrame === 'function'
  ? self.requestAnimationFrame.bind(self) : (fn) => setTimeout(() => fn(performance.now()), 16);
const cancelFrame = typeof self.cancelAnimationFrame === 'function'
  ? self.cancelAnimationFrame.bind(self) : clearTimeout;

function pause() {
  if (pending !== null) cancelFrame(pending);
  pending = null;
  previousFrame = undefined;
}

function fail(error) {
  stopped = true;
  pause();
  self.postMessage({ type: 'error', reason: error?.message ?? String(error) });
}

function schedule() {
  if (needsFrame && !stopped && pending === null && visible && renderer) pending = requestFrame(draw);
}

function invalidate() {
  needsFrame = true;
  schedule();
}

function sameLoad(a, b) {
  return a && b && a.kind === b.kind && a.id === b.id;
}

function append({ headers, sessions = [] }) {
  if (!Array.isArray(headers) || !Array.isArray(sessions)) throw new TypeError('Expected live graph headers and sessions');
  if (!headers.length && !sessions.length) return;
  if (!projection.append(headers, sessions)) {
    self.postMessage({ type: 'capacity' });
    return;
  }
  for (const [handle, attempt] of loadAttempts) {
    if (!sameLoad(attempt, projection.loads[handle])) loadAttempts.delete(handle);
  }
  projectionDirty = true;
  repaint = true;
  invalidate();
}

function input({ args, previewTap }) {
  const selectedRow = engine.input(...args);
  if (selectedRow || args[0] === ACTION.activate) pendingPreviewTap = selectedRow ? previewTap : undefined;
  const handle = engine.takeLoad();
  const load = appliedLoads[handle];
  // Hit testing still uses the last projected scene while appends await the next frame.
  if (!sameLoad(load, projection.loads[handle]) || loadAttempts.get(handle)?.pending) return;
  const request = ++nextLoadRequest;
  loadAttempts.set(handle, { ...load, request, pending: true });
  self.postMessage({ type: 'load-region', handle, request, ...load });
}

function jumpTo(id) {
  pendingPreviewTap = undefined;
  const handle = projection.handleForId(id);
  if (handle === undefined) {
    self.postMessage({ type: 'jump-error', id });
    return;
  }
  engine.input(ACTION.jump, handle);
  lastStatus = undefined;
  repaint = true;
}

function finishLoad({ handle, request, ok }) {
  const attempt = loadAttempts.get(handle);
  if (!attempt?.pending || attempt.request !== request) return;
  if (ok) loadAttempts.delete(handle);
  else attempt.pending = false;
  repaint = true;
  invalidate();
}

function liveSelection(section, message) {
  const label = projection.labels[section];
  const header = projection.raw[message < 0 ? section : message];
  if (!label || (message >= 0 && !header)) return null;
  const text = message < 0 ? liveTitleText(label) : liveMessageText(header);
  if (!header) return { section, message, text };
  const { id: realId, parentId, role, timestamp } = header;
  return { section, message, text, realId, parentId, role, timestamp };
}

function reportStatus({ zoom, mode, expanded, section, message }) {
  zoom = Math.round(zoom * 100);
  const { loadedMessages, hasUnknownParents } = projection;
  const selection = liveSelection(section, message);
  const id = selection?.realId ?? null;
  if (id !== navigationId) {
    navigationId = id;
    branchOffset = 0;
  }
  const navigation = projection.navigationFor(id, branchOffset);
  branchOffset = navigation?.offset ?? 0;
  const key = JSON.stringify([loadedMessages, hasUnknownParents, zoom, mode, expanded, selection, navigation]);
  // An accepted tap opens the preview even if the selected row hasn't changed.
  const previewTap = message >= 0 && selection ? pendingPreviewTap : undefined;
  pendingPreviewTap = undefined;
  if (key === lastStatus && !previewTap) return;
  lastStatus = key;
  self.postMessage({ type: 'status', zoom, mode, expanded, loadedMessages, hasUnknownParents, selection, navigation,
    ...(previewTap ? { previewTap } : {}),
  });
}

function draw(now) {
  pending = null;
  try {
    if (projectionDirty) {
      const snapshot = projection.snapshot();
      // A blank startup frame must not consume the initial camera framing.
      const restart = !hasProjectedContent && snapshot.exchanges.length > 0;
      engine.project(snapshot, restart);
      if (restart) hasProjectedContent = true;
      appliedLoads = projection.loads.slice();
      projectionDirty = false;
      for (const message of pendingInputs.splice(0)) input(message);
      if (pendingJump !== undefined) {
        jumpTo(pendingJump);
        pendingJump = undefined;
      }
    }
    // Metadata-only updates and repeated jumps can still need a status. Request paint without moving the camera.
    if (repaint) engine.input(ACTION.pan, 0, 0);
    repaint = false;
    const batch = engine.frame(previousFrame === undefined ? 16 : now - previousFrame);
    needsFrame = Boolean(batch?.more);
    previousFrame = needsFrame ? now : undefined;
    if (!batch) return;
    renderer.draw(batch);
    reportStatus(batch.status);
    schedule();
  } catch (error) {
    fail(error);
  }
}

function resize() {
  if (!renderer) return;
  const { width, height, dpr } = size;
  const scale = Math.min(dpr, 2, 4096 / Math.max(width, height));
  canvas.width = Math.max(1, Math.round(width * scale));
  canvas.height = Math.max(1, Math.round(height * scale));
  renderer.resize(width, height);
  engine.input(ACTION.resize, width, height);
  invalidate();
}

function useFallback(reason) {
  renderer = createCanvas2D(canvas, atlas);
  self.postMessage({ type: 'backend', backend: 'Canvas 2D fallback', reason });
  resize();
}

function replaceForFallback(reason) {
  pause();
  renderer = null;
  self.postMessage({ type: 'replace-canvas', reason });
}

async function start(message) {
  canvas = message.canvas;
  size = message.size;
  visible = message.visible;
  engine = await createEngine(message.bytes, size.width, size.height, message.reducedMotion, []);
  append(message);
  for (const incoming of pendingAppends.splice(0)) append(incoming);
  atlas = createLabelAtlas(projection.labels, (handle) => {
    const attempt = loadAttempts.get(handle);
    if (attempt) return attempt.pending ? 'Loading…' : 'Retry';
  });
  let gpu;
  try {
    gpu = await prepareWebGPU(atlas);
  } catch (error) {
    useFallback(error.message);
    return;
  }
  try {
    renderer = gpu.attach(canvas);
  } catch (error) {
    gpu.device.destroy();
    replaceForFallback(error.message);
    return;
  }
  let usingGpu = true;
  const onGpuFailure = (reason) => {
    if (!usingGpu || stopped) return;
    usingGpu = false;
    replaceForFallback(reason);
    gpu.device.destroy();
  };
  gpu.device.lost.then(({ message }) => onGpuFailure(message || 'WebGPU device lost'));
  gpu.device.addEventListener('uncapturederror', (event) => onGpuFailure(event.error.message));
  self.postMessage({ type: 'backend', backend: 'WebGPU' });
  resize();
}

self.onmessage = ({ data: message }) => {
  if (stopped) return;
  try {
    switch (message.type) {
      case 'start': start(message).catch(fail); break;
      case 'replace-canvas':
        canvas = message.canvas;
        useFallback(message.reason);
        break;
      case 'resize': size = message.size; resize(); break;
      case 'visible':
        visible = message.value;
        if (visible) schedule();
        else pause();
        break;
      case 'input':
        if (appliedLoads) input(message);
        else pendingInputs.push(message);
        invalidate();
        break;
      case 'append':
        if (engine) append(message);
        else pendingAppends.push(message);
        break;
      case 'jump':
        if (typeof message.id !== 'string') break;
        pendingPreviewTap = undefined;
        if (projectionDirty) pendingJump = message.id;
        else jumpTo(message.id);
        invalidate();
        break;
      case 'branches':
        if (typeof message.id !== 'string' || message.id !== navigationId ||
            !Number.isSafeInteger(message.offset) || message.offset === branchOffset) break;
        branchOffset = message.offset;
        repaint = true;
        invalidate();
        break;
      case 'load-region-result': finishLoad(message); break;
    }
  } catch (error) {
    fail(error);
  }
};
