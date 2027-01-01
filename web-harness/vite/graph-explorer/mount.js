import engineUrl from './engine.wasm?url&no-inline';
import { ACTION } from './engine.js';
import { createNavigation } from './navigation.js';
import './graph-explorer.css';

const MODES = ['Overview', 'Hybrid', 'Messages'];
let nextInspectorId = 0;

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text) node.textContent = text;
  return node;
}

export function mount(host, readBody, loadAll, retry, onCapacity, loadRegion) {
  const lifetime = new AbortController();
  const on = (target, name, fn, options) => target.addEventListener(name, fn, { ...options, signal: lifetime.signal });
  const root = element('section', 'gx-shell');
  root.setAttribute('aria-label', 'Graph Explorer');

  const controls = element('div', 'gx-controls');
  const modes = element('div', 'gx-modes');
  modes.setAttribute('role', 'group');
  modes.setAttribute('aria-label', 'Level of detail');
  const viewport = element('div', 'gx-viewport-controls');
  viewport.setAttribute('role', 'group');
  viewport.setAttribute('aria-label', 'Viewport');
  const graphButtons = [];
  const button = (parent, text, label, action) => {
    const node = element('button', '', text);
    node.type = 'button';
    if (label) { node.setAttribute('aria-label', label); node.title = label; }
    on(node, 'click', action);
    parent.append(node);
    return node;
  };
  const graphButton = (parent, text, label, action) => {
    const node = button(parent, text, label, action);
    node.disabled = true;
    graphButtons.push(node);
    return node;
  };
  const modeButtons = MODES.map((name, i) => graphButton(modes, name, null, () => input(ACTION.mode, i)));
  modeButtons.forEach((node, i) => node.setAttribute('aria-pressed', String(i === 1)));
  graphButton(viewport, '−', 'Zoom out', () => input(ACTION.zoom, -1, -1, 0.8));
  const zoom = element('span', 'gx-zoom', '—');
  viewport.append(zoom);
  graphButton(viewport, '+', 'Zoom in', () => input(ACTION.zoom, -1, -1, 1.25));
  graphButton(viewport, 'Reset', 'Reset view and section choices', () => input(ACTION.reset));
  graphButton(viewport, 'Fit view', null, () => input(ACTION.fit));
  controls.append(modes, viewport);
  const loadAllButton = button(controls, 'Load all', null, () => { if (pageStatus === 'more') loadAll(); });
  loadAllButton.className = 'gx-load-all';
  loadAllButton.hidden = true;

  const stage = element('div', 'gx-stage');
  const surface = element('div', 'gx-surface');
  const unknownParents = element('p', 'gx-unknown-parents');
  unknownParents.hidden = true;
  unknownParents.append(element('i', 'gx-dot-amber'), 'Earlier messages not loaded');
  const backend = element('span', 'gx-backend');
  backend.setAttribute('role', 'status');
  backend.hidden = true;
  surface.append(backend);
  const notice = element('div', 'gx-notice');
  const noticeText = element('p');
  noticeText.setAttribute('role', 'status');
  notice.append(noticeText);
  const retryButton = button(notice, 'Retry', null, () => { if (pageStatus === 'error') retry(); });
  retryButton.hidden = true;

  const inspector = element('section', 'gx-inspector');
  inspector.hidden = true;
  const inspectorTitle = element('h2');
  inspectorTitle.id = `gx-message-title-${++nextInspectorId}`;
  inspector.setAttribute('aria-labelledby', inspectorTitle.id);
  const inspectorHeader = element('div', 'gx-inspector-header');
  inspectorHeader.append(inspectorTitle);
  const closeInspector = button(inspectorHeader, 'Close', 'Close message preview', dismissInspector);
  closeInspector.setAttribute('aria-keyshortcuts', 'Escape');
  const inspectorContent = element('div', 'gx-inspector-content');
  inspectorContent.tabIndex = 0;
  inspectorContent.setAttribute('role', 'group');
  inspectorContent.setAttribute('aria-label', 'Message details');
  const messagePreview = element('p');
  const messageDetails = element('dl');
  function detail(label) {
    const entry = element('div');
    const value = element('dd');
    entry.append(element('dt', '', label), value);
    messageDetails.append(entry);
    return value;
  }
  const messageId = detail('ID');
  const messageRole = detail('Role');
  const messageParent = detail('Parent');
  const messageTime = element('time');
  detail('Timestamp').append(messageTime);
  inspectorContent.append(messageDetails, messagePreview);
  inspector.append(inspectorHeader, inspectorContent);
  const navigation = createNavigation({ element, button, on, jump, send: (data) => send(data), loadRegion });
  stage.append(surface, unknownParents, notice, navigation.root, inspector);
  root.append(controls, stage);
  host.append(root);

  const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
  const pendingAppends = [];
  let canvas, worker, ready = false, disposed = false, startupTimeout;
  let pageStatus = 'loading', rendererError, hasMessages = false;
  let size, inspectedMessage = null;
  let tapId = 0, dismissedTapId = 0, lastPreviewTapId = 0;
  let bodyRequest = 0;
  let jumpTarget, jumpError = false;
  const pointers = new Map();
  let moved = false;
  const send = (data, transfer) => worker?.postMessage(data, transfer ?? []);
  const focusCanvas = () => canvas?.focus({ preventScroll: true });

  function cancelJump() {
    navigation.cancelParent();
    jumpTarget = undefined;
    if (jumpError) {
      jumpError = false;
      renderNotice();
    }
  }

  function jump(id) {
    if (disposed || rendererError || typeof id !== 'string') return;
    cancelJump();
    dismissInspector();
    focusCanvas();
    navigation.close();
    jumpTarget = id;
    send({ type: 'jump', id });
  }

  function input(...args) {
    if (!ready) return;
    if ([ACTION.mode, ACTION.reset, ACTION.focus, ACTION.toggle, ACTION.turn].includes(args[0])) cancelJump();
    send({ type: 'input', args });
  }

  function renderNotice() {
    let text = rendererError ?? '';
    if (!rendererError) {
      switch (pageStatus) {
        case 'loading': text = hasMessages ? 'Loading more messages…' : 'Loading messages…'; break;
        case 'all': text = 'Loading all messages…'; break;
        case 'empty': text = 'No messages found.'; break;
        case 'error': text = 'Could not load messages.'; break;
        case 'capacity': text = 'Graph message limit reached. Older messages could not be loaded.'; break;
        default: if (!ready) text = 'Starting the graph worker…';
      }
      if (jumpError) text = `${text} Could not go to that message. Try again.`.trim();
    }
    if (noticeText.textContent !== text) noticeText.textContent = text;
    notice.hidden = !text;
    notice.classList.toggle('gx-notice-progressive', hasMessages);
    retryButton.hidden = pageStatus !== 'error';
    loadAllButton.hidden = Boolean(rendererError) || (pageStatus !== 'more' && pageStatus !== 'all');
    loadAllButton.disabled = pageStatus !== 'more';
  }

  const measure = () => {
    const { width, height } = surface.getBoundingClientRect();
    const next = { width: Math.max(1, width), height: Math.max(1, height), dpr: devicePixelRatio || 1 };
    if (next.width !== size?.width || next.height !== size?.height || next.dpr !== size?.dpr) {
      size = next;
      send({ type: 'resize', size });
    }
  };
  const observer = new ResizeObserver(measure);
  observer.observe(surface);
  on(root, 'keydown', (event) => {
    if (event.key !== 'Escape') return;
    if (!navigation.close()) {
      if (inspector.hidden) return;
      dismissInspector();
    }
    event.preventDefault();
    event.stopPropagation();
  });
  on(window, 'resize', measure);
  on(document, 'visibilitychange', () => send({ type: 'visible', value: !document.hidden }));
  on(reducedMotion, 'change', ({ matches }) => send({ type: 'input', args: [ACTION.motion, Number(matches)] }));

  function fail(reason) {
    if (disposed) return;
    clearTimeout(startupTimeout);
    worker?.terminate();
    worker = undefined;
    pendingAppends.length = 0;
    ready = false;
    rendererError = `Graph Explorer unavailable. ${reason}`;
    backend.hidden = true;
    unknownParents.hidden = true;
    jumpTarget = undefined;
    if (navigation.update(null)) focusCanvas();
    hideInspector();
    graphButtons.forEach((node) => { node.disabled = true; });
    renderNotice();
  }

  function keydown(event) {
    const { key } = event;
    const pan = event.shiftKey ? 100 : 36;
    const steps = {
      ArrowLeft: [ACTION.pan, pan, 0], ArrowRight: [ACTION.pan, -pan, 0],
      ArrowUp: [ACTION.pan, 0, pan], ArrowDown: [ACTION.pan, 0, -pan],
      '+': [ACTION.zoom, -1, -1, 1.25], '=': [ACTION.zoom, -1, -1, 1.25],
      '-': [ACTION.zoom, -1, -1, 0.8], '0': [ACTION.reset],
      '[': [ACTION.focus, -1], ']': [ACTION.focus, 1], Enter: [event.shiftKey ? ACTION.turn : ACTION.toggle], ' ': [ACTION.toggle],
    };
    if (ready && !event.ctrlKey && !event.metaKey && !event.altKey && Object.hasOwn(steps, key)) {
      event.preventDefault();
      event.stopPropagation();
      input(...steps[key]);
    }
  }

  function makeCanvas() {
    const hadFocus = document.activeElement === canvas;
    for (const id of pointers.keys()) {
      if (surface.hasPointerCapture(id)) surface.releasePointerCapture(id);
    }
    pointers.clear();
    surface.classList.remove('gx-dragging');
    moved = false;
    const next = element('canvas', 'gx-canvas');
    next.tabIndex = 0;
    next.setAttribute('aria-label', 'Message graph. Arrow keys pan, plus and minus zoom, bracket keys select sections, Enter expands or collapses a section, Shift+Enter expands or collapses its exchange, and zero resets the view.');
    next.setAttribute('aria-keyshortcuts', 'ArrowUp ArrowDown ArrowLeft ArrowRight + - [ ] Enter Shift+Enter 0');
    if (canvas) canvas.replaceWith(next);
    else surface.prepend(next);
    canvas = next;
    if (hadFocus) canvas.focus({ preventScroll: true });
  }

  // Listen on the stable surface so a failed GPU canvas can be replaced without retaining listeners.
  on(surface, 'keydown', keydown);
  const position = (event) => {
    const box = surface.getBoundingClientRect();
    return { x: event.clientX - box.left, y: event.clientY - box.top };
  };
  on(surface, 'wheel', (event) => {
    if (!ready) return;
    event.preventDefault();
    const { x, y } = position(event);
    const unit = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? size.height : 1;
    const amount = Math.max(-1, Math.min(1, -event.deltaY * unit * 0.0016));
    input(ACTION.zoom, x, y, Math.exp(amount));
  }, { passive: false });
  on(surface, 'pointerdown', (event) => {
    if (!ready || event.button !== 0 || pointers.size >= 2) return;
    canvas.focus({ preventScroll: true });
    if (pointers.size === 0) moved = false;
    pointers.set(event.pointerId, position(event));
    if (pointers.size === 2) moved = true;
    surface.setPointerCapture(event.pointerId);
  });
  on(surface, 'pointermove', (event) => {
    const before = pointers.get(event.pointerId);
    if (!before) return;
    const after = position(event);
    const other = [...pointers].find(([id]) => id !== event.pointerId)?.[1];
    const dx = after.x - before.x;
    const dy = after.y - before.y;
    if (!moved && Math.hypot(dx, dy) < 4) return;
    pointers.set(event.pointerId, after);
    moved = true;
    surface.classList.add('gx-dragging');
    if (other) {
      const from = Math.hypot(before.x - other.x, before.y - other.y);
      const to = Math.hypot(after.x - other.x, after.y - other.y);
      input(ACTION.pan, dx / 2, dy / 2);
      if (from > 1 && to > 1) input(ACTION.zoom, (after.x + other.x) / 2, (after.y + other.y) / 2, to / from);
    } else input(ACTION.pan, dx, dy);
  });
  const finish = (event) => {
    if (!pointers.delete(event.pointerId)) return;
    if (!moved && event.type === 'pointerup') {
      const { x, y } = position(event);
      const { top, height } = stage.getBoundingClientRect();
      const side = event.clientY < top + height / 2 ? 'bottom' : 'top';
      cancelJump();
      send({ type: 'input', args: [ACTION.activate, x, y], previewTap: { id: ++tapId, side } });
    }
    if (!pointers.size) surface.classList.remove('gx-dragging');
  };
  on(surface, 'pointerup', finish);
  on(surface, 'pointercancel', finish);
  on(surface, 'lostpointercapture', finish);

  function hideInspector() {
    const hadFocus = inspector.contains(document.activeElement);
    inspectedMessage = null;
    bodyRequest++;
    messagePreview.textContent = '';
    inspector.hidden = true;
    if (hadFocus) canvas.focus({ preventScroll: true });
  }

  function dismissInspector() {
    dismissedTapId = tapId;
    hideInspector();
  }

  async function loadBody(realId, request) {
    let text;
    try {
      const body = await readBody(realId);
      text = body === '' ? 'This message has no body.' : body;
    } catch {
      text = 'Could not load the message body.';
    }
    if (!disposed && request === bodyRequest) messagePreview.textContent = text;
  }

  async function requestRegion({ kind, id, handle, request }) {
    const requester = worker;
    let ok = false;
    try {
      await loadRegion(kind, id);
      ok = true;
    } catch {
      // The worker leaves the lazy card available for retry.
    }
    if (!disposed && worker === requester) send({ type: 'load-region-result', handle, request, ok });
  }

  function updateStatus(data) {
    zoom.textContent = `${data.zoom}%`;
    modeButtons.forEach((node, i) => node.setAttribute('aria-pressed', String(i === data.mode)));
    unknownParents.hidden = !data.hasUnknownParents;
    const nowHasMessages = data.loadedMessages > 0;
    if (hasMessages !== nowHasMessages) {
      hasMessages = nowHasMessages;
      renderNotice();
    }

    if (data.navigation?.id === jumpTarget) jumpTarget = undefined;
    if (navigation.update(data.navigation ?? null)) focusCanvas();
    const { selection: selected, previewTap } = data;
    const realId = selected?.message >= 0 ? selected.realId : null;
    if (inspectedMessage !== null && realId !== inspectedMessage) hideInspector();
    if (typeof realId !== 'string' || !previewTap || previewTap.id !== tapId
      || previewTap.id <= Math.max(dismissedTapId, lastPreviewTapId)) return;

    lastPreviewTapId = previewTap.id;
    inspectedMessage = realId;
    inspector.dataset.side = previewTap.side;
    inspectorTitle.textContent = selected.text;
    messageId.textContent = realId;
    messageRole.textContent = selected.role;
    messageParent.textContent = selected.parentId ?? 'Root';
    messageTime.dateTime = selected.timestamp;
    messageTime.textContent = selected.timestamp;
    messagePreview.textContent = 'Loading message…';
    inspector.hidden = false;
    inspectorContent.scrollTop = 0;
    loadBody(realId, ++bodyRequest);
  }

  async function start() {
    makeCanvas();
    if (typeof canvas.transferControlToOffscreen !== 'function') {
      fail('This browser cannot transfer a canvas to a worker.');
      return;
    }
    try {
      const response = await fetch(engineUrl, { signal: lifetime.signal });
      if (!response.ok) throw new Error(`Could not load the Blood module (${response.status}).`);
      const bytes = await response.arrayBuffer();
      if (disposed) return;
      measure();
      worker = new Worker(new URL('./graph-layout-worker.js', import.meta.url), { type: 'module', name: 'Graph Explorer' });
      worker.onerror = (event) => fail(event.message || 'The graph worker stopped.');
      worker.onmessage = ({ data }) => {
        if (disposed || !worker) return;
        switch (data.type) {
          case 'replace-canvas': {
            makeCanvas();
            try {
              const offscreen = canvas.transferControlToOffscreen();
              send({ type: 'replace-canvas', canvas: offscreen, reason: data.reason }, [offscreen]);
            } catch (error) { fail(error.message); }
            break;
          }
          case 'backend': {
            clearTimeout(startupTimeout);
            ready = true;
            const label = data.backend === 'WebGPU' ? 'WebGPU' : 'Canvas 2D';
            backend.textContent = label;
            backend.dataset.backend = label;
            backend.setAttribute('aria-label', `Graph renderer: ${label}`);
            backend.title = data.reason ? `Graph renderer: ${label} (${data.reason})` : `Graph renderer: ${label}`;
            backend.hidden = false;
            graphButtons.forEach((node) => { node.disabled = false; });
            renderNotice();
            break;
          }
          case 'status': updateStatus(data); break;
          case 'jump-error':
            if (data.id === jumpTarget) {
              jumpTarget = undefined;
              jumpError = true;
              renderNotice();
            }
            break;
          case 'load-region': requestRegion(data); break;
          case 'capacity': onCapacity(); break;
          case 'error': fail(data.reason); break;
        }
      };
      const offscreen = canvas.transferControlToOffscreen();
      // Preserve append boundaries: the worker accepts or rejects each batch together.
      const firstAppend = pendingAppends.shift() ?? { headers: [], sessions: [] };
      send({
        type: 'start', canvas: offscreen, bytes, size, reducedMotion: reducedMotion.matches,
        visible: !document.hidden, ...firstAppend,
      }, [offscreen, bytes]);
      for (const append of pendingAppends.splice(0)) send({ type: 'append', ...append });
      if (jumpTarget !== undefined) send({ type: 'jump', id: jumpTarget });
      startupTimeout = setTimeout(() => fail('The graph worker did not start in time.'), 12000);
    } catch (error) {
      fail(error.message);
    }
  }

  renderNotice();
  start();
  return {
    append(headers, sessions = []) {
      if (disposed || rendererError) return;
      if (worker) send({ type: 'append', headers, sessions });
      else pendingAppends.push({ headers, sessions });
    },
    jump,
    state(status) {
      if (disposed) return;
      pageStatus = status;
      renderNotice();
    },
    dispose() {
      if (disposed) return;
      disposed = true;
      lifetime.abort();
      observer.disconnect();
      clearTimeout(startupTimeout);
      worker?.terminate();
      worker = undefined;
      pendingAppends.length = 0;
      jumpTarget = undefined;
      navigation.update(null);
      root.remove();
    },
  };
}

globalThis.yallmoGraphExplorer = { mount };
