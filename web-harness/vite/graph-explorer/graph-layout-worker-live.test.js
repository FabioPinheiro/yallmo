import { readFile } from 'node:fs/promises';
import assert from 'node:assert/strict';
import test from 'node:test';
import { ACTION, DELTA_CAPACITY, SECTION_CAPACITY } from './engine.js';
import { ATLAS } from './labels.js';

const bytes = await readFile(new URL('./engine.wasm', import.meta.url));
const timestamp = '2026-07-07T21:16:17.456001+02:00';
const header = (id, parentId, fields) => ({ id, parentId, timestamp, role: 'assistant', agentId: 'agent-a', ...fields });

async function worker(t, name) {
  const canvases = [];
  class Canvas {
    constructor() { canvases.push(this); }
    painted = new Map();
    labels = new Map();
    getContext() {
      return {
        scale() {}, setTransform() {}, save() {}, resetTransform() {}, restore() {},
        beginPath() {}, roundRect() {}, fill() {}, fillRect() {},
        measureText(text) {
          assert.ok(text.length <= 71, 'bound incoming text before measuring it');
          return { width: text.length * 7 };
        },
        fillText: (text, x, y) => this.painted.set(x / (ATLAS.width / 2) + (y / (ATLAS.height / 2) - 0.5) * ATLAS.columns, text),
        clearRect: () => this.labels.clear(),
        drawImage: (...args) => {
          if (args.length !== 9) return;
          const [source, sx, sy, , , x, y] = args;
          const slot = sx / ATLAS.width + sy / ATLAS.height * ATLAS.columns;
          if (this === canvas) this.labels.set(source.painted.get(slot), { x, y });
          else this.painted.set(slot, source.painted.get(slot));
        },
      };
    }
  }
  const canvas = new Canvas();
  const messages = [];
  let frame;
  let now = 0;
  const { promise: backend, resolve: onBackend, reject: onError } = Promise.withResolvers();
  const self = {
    postMessage(message) {
      messages.push(message);
      if (message.type === 'backend') onBackend(message);
      if (message.type === 'error') onError(new Error(message.reason));
    },
    requestAnimationFrame(fn) {
      assert.equal(frame, undefined, 'coalesces requests into a single frame');
      frame = fn;
      return 1;
    },
    cancelAnimationFrame() { frame = undefined; },
  };
  Object.assign(globalThis, { self, OffscreenCanvas: Canvas });
  t.after(() => { delete globalThis.self; delete globalThis.OffscreenCanvas; });
  await import(`./graph-layout-worker.js?${name}`);
  const send = (data) => self.onmessage({ data });
  const settle = () => {
    for (let count = 0; frame; count++) {
      assert.ok(count < 10, 'reduced-motion frames settle');
      const draw = frame;
      frame = undefined;
      draw(now += 16);
    }
    assert.equal(messages.find(({ type }) => type === 'error'), undefined);
    return messages.findLast(({ type }) => type === 'status');
  };
  const timeout = setTimeout(() => onError(new Error('worker did not start')), 2000);
  t.after(() => clearTimeout(timeout));
  const activate = (text, id, dx = 10) => {
    const position = canvas.labels.get(text);
    assert.ok(position, `visible label: ${text}`);
    send({ type: 'input', args: [ACTION.activate, position.x + dx, position.y + 8], previewTap: { id, side: 'top' } });
  };
  return {
    canvas, canvases, messages, backend, settle, activate,
    get scheduled() { return Boolean(frame); },
    start: (headers, sessions = []) => send({ type: 'start', bytes, canvas, headers, sessions,
      size: { width: 1500, height: 670, dpr: 1 }, visible: true, reducedMotion: true }),
    append: (headers, sessions = []) => send({ type: 'append', headers, sessions }),
    finishLoad: ({ handle, request }, ok) => send({ type: 'load-region-result', handle, request, ok }),
    visible: (value) => send({ type: 'visible', value }),
    input: (...args) => send({ type: 'input', args }),
    jump: (id) => send({ type: 'jump', id }),
    branches: (id, offset) => send({ type: 'branches', id, offset }),
    tap(...args) {
      activate(...args);
      return settle();
    },
  };
}

test('graph-layout-worker queues live appends, resolves parents and keeps section selection and recency', async (t) => {
  const live = await worker(t, 'live');
  const title = 'result · build';
  const row = 'result · 0123456789a… · build';
  const headers = [
    header(`sha256:${'0123456789abcdef'.repeat(4)}`, 'absent-parent', { role: 'result', toolName: 'build', content: 'not a caption' }),
    header('other-peer', 'other-parent', { role: 'r'.repeat(10_000), agentId: 'a'.repeat(10_000), timestamp: '2026-07-07T19:16:17Z' }),
    header('loaded-parent', null, { role: 'call', toolName: 'build', timestamp: '2026-07-07T19:16:15Z' }),
    header('missing-peer', 'absent-parent', { timestamp: '2026-07-07T19:16:14Z' }),
    header('sha256:legacy-id', 'loaded-parent', { agentId: 'legacy-agent', timestamp: '2026-07-07T19:16:13Z' }),
  ];
  live.append([header('other-parent', null, { timestamp: '2026-07-07T19:16:12Z' })]);
  live.start(headers);
  live.append([header('queued', null, { timestamp: '2026-07-07T19:16:11Z' }), headers[0]]);
  assert.equal((await live.backend).backend, 'Canvas 2D fallback');
  const { canvas, canvases, messages } = live;
  const first = live.settle();
  assert.deepEqual(first, { type: 'status', zoom: first.zoom, mode: 1, expanded: 1,
    loadedMessages: 7, hasUnknownParents: true, selection: null, navigation: null });
  assert.ok(Number.isInteger(first.zoom) && first.zoom > 0);
  assert.ok(canvas.labels.has('2026-07-07 19:16:17 UTC'), 'the summary uses the message timestamp');
  assert.ok(canvas.labels.get('call · build').y < canvas.labels.get('assistant · legacy-agent').y,
    'the loaded parent is above its child');

  const selected = live.tap(title, 1);
  const expected = { section: 0, realId: headers[0].id, parentId: 'absent-parent', role: 'result', timestamp };
  assert.deepEqual(selected.selection, { ...expected, message: -1, text: title });
  assert.deepEqual(selected.navigation, { id: headers[0].id, parentId: 'absent-parent', parentLoaded: false,
    forkId: null, children: [], offset: 0, total: 0, loaded: 0 });
  assert.equal(selected.previewTap, undefined);
  live.tap(title, 2);
  const selectedRow = live.tap(row, 3);
  assert.deepEqual(selectedRow.selection, { ...expected, message: expected.section, text: row });
  assert.deepEqual(selectedRow.previewTap, { id: 3, side: 'top' });
  assert.deepEqual(live.tap(row, 4).previewTap, { id: 4, side: 'top' }, 'a repeat row tap still requests preview');

  live.input(ACTION.zoom, -1, -1, 1.15);
  const navigated = live.settle();
  assert.notEqual(navigated.zoom, first.zoom);
  live.visible(false);
  live.append([
    header('zz-older', null, { timestamp: '2026-07-07T19:16:17.456Z' }),
    header('absent-parent', null, { agentId: 'late-parent', timestamp: '2026-07-07T19:16:10Z' }),
  ]);
  assert.equal(live.scheduled, false, 'hidden appends do not draw');
  live.visible(true);
  const older = live.settle();
  assert.equal(older.loadedMessages, 9);
  assert.equal(older.hasUnknownParents, false);
  assert.deepEqual(older.selection, selectedRow.selection);
  assert.equal(older.zoom, navigated.zoom);
  assert.equal(older.expanded, 1, 'a lower timestamp cannot take latest even with a larger ID');
  assert.equal(older.previewTap, undefined);
  assert.ok(canvas.labels.get('assistant · late-parent').y < canvas.labels.get(title).y, 'parent hydration adds the real edge');

  const messageCount = messages.length;
  live.append([headers[0], headers[0]]);
  live.settle();
  assert.equal(messages.length, messageCount, 'an unchanged replay publishes no status');

  live.append([header('zz-new', headers[0].id, { role: 'event', timestamp: '2026-07-07T19:16:17.456001Z' })]);
  const newer = live.settle();
  assert.equal(newer.loadedMessages, 10);
  assert.deepEqual(newer.selection, selectedRow.selection);
  assert.equal(newer.zoom, navigated.zoom);
  assert.equal(newer.expanded, 2, 'the larger ID at the same instant becomes latest without closing the selected row');
  assert.ok(canvas.labels.has('event · zz-new · agent-a'), 'an appended row is painted by the original atlas');
  assert.equal(canvases.length, 3, 'one atlas and one tinted canvas for the lifetime of the fallback');

  live.append([header('aa-new', 'zz-new', { timestamp: '2026-07-07T19:16:17.456002Z' })]);
  live.settle();
  live.input(ACTION.reset);
  const reset = live.settle();
  assert.equal(reset.expanded, 1);
  assert.ok(canvas.labels.has('assistant · aa-new · agent-a'), 'a later fractional timestamp wins over a higher ID');
});

test('graph-layout-worker jumps to newly appended real IDs after projection without previewing', async (t) => {
  const live = await worker(t, 'jump');
  const boot = header('boot', 'older', { childCount: 1 });
  live.start([]);
  live.jump('superseded');
  live.append([boot]);
  live.jump(boot.id);
  await live.backend;
  const first = live.settle();
  assert.equal(first.selection.realId, boot.id);
  assert.ok(first.selection.message >= 0, 'a jump selects the raw row');
  assert.deepEqual(first.navigation, { id: boot.id, parentId: 'older', parentLoaded: false,
    forkId: null, children: [], offset: 0, total: 1, loaded: 0 });
  assert.equal(first.previewTap, undefined);

  live.jump('older');
  assert.deepEqual(live.messages.at(-1), { type: 'jump-error', id: 'older' }, 'a virtual parent is not jumpable');
  const during = header('during', boot.id, { content: 'must not be posted' });
  live.append([header('older', null, { childCount: 3 }), during]);
  live.jump(during.id);
  const selected = live.settle();
  assert.deepEqual(selected.selection, { section: selected.selection.section, message: selected.selection.message,
    realId: during.id, parentId: boot.id, role: during.role, timestamp, text: 'assistant · during · agent-a' });
  assert.deepEqual(selected.navigation, { id: during.id, parentId: boot.id, parentLoaded: true,
    forkId: 'older', children: [], offset: 0, total: 0, loaded: 0 });
  assert.equal(selected.previewTap, undefined);

  assert.deepEqual(live.tap(selected.selection.text, 1).previewTap, { id: 1, side: 'top' });
  live.activate(selected.selection.text, 2);
  const before = live.messages.length;
  live.jump(during.id);
  assert.deepEqual(live.settle(), selected);
  assert.deepEqual(live.messages.slice(before), [selected], 'a repeated jump reports once and discards a pending tap');
  assert.deepEqual(live.messages.filter(({ type }) => type !== 'status' && type !== 'backend'),
    [{ type: 'jump-error', id: 'older' }], 'jumps do not request loads, and only the latest startup jump is consumed');
});

test('graph-layout-worker pages only the selected real children and clamps when edits shrink the list', async (t) => {
  const live = await worker(t, 'branches');
  const fork = header('fork', 'root', { childCount: 40 });
  const children = Array.from({ length: 34 }, (_, i) => header(`child-${String(i).padStart(2, '0')}`, fork.id));
  live.start([header('root', null), fork, ...children.toReversed()]);
  await live.backend;
  live.jump(fork.id);
  const first = live.settle();
  assert.deepEqual(first.navigation, { id: fork.id, parentId: 'root', parentLoaded: true, forkId: null, offset: 0,
    total: 40, loaded: 34, children: children.slice(0, 16).map(({ id }) => ({ id, label: `assistant · agent-a · ${id}` })) });

  live.branches('root', 16);
  assert.equal(live.scheduled, false, 'a branch request for a stale selection is ignored');
  live.branches(fork.id, 32);
  const second = live.settle();
  assert.equal(second.navigation.offset, 32);
  assert.deepEqual(second.navigation.children.map(({ id }) => id), children.slice(32).map(({ id }) => id));
  assert.equal(second.previewTap, undefined);
  const before = live.messages.length;
  live.branches(fork.id, 999);
  live.settle();
  assert.equal(live.messages.length, before, 'equivalent clamped navigation is deduplicated');

  live.append(children.slice(32).map((child) => ({ ...child, parentId: 'root' })));
  const clamped = live.settle();
  assert.equal(clamped.navigation.offset, 16);
  assert.equal(clamped.navigation.loaded, 32);
  assert.equal(clamped.navigation.total, 40);
  assert.equal(clamped.navigation.forkId, 'root', 'edited direct edges also update nearest known forks');
  assert.deepEqual(clamped.navigation.children.map(({ id }) => id), children.slice(16, 32).map(({ id }) => id));

  live.jump(children[0].id);
  assert.equal(live.settle().navigation.forkId, fork.id);
  live.jump(fork.id);
  assert.equal(live.settle().navigation.offset, 0, 'a new selection resets pagination');
  assert.deepEqual(live.messages.filter(({ type }) => type === 'load-region'), [], 'paging serves only loaded data');
});

test('graph-layout-worker selects raw messages inside a folded agent activity card', async (t) => {
  const live = await worker(t, 'activity');
  const thought = header('thought', null, { role: 'reasoning', childCount: 1 });
  const call = header('call', thought.id, { role: 'tool_call', toolName: 'build', toolCallId: 'invocation', childCount: 1 });
  const result = header('result', call.id, { role: 'tool_result', toolName: 'build', toolCallId: 'invocation', pairedWithParent: true });
  live.start([thought]);
  live.append([call]);
  await live.backend;
  live.append([result]);
  assert.equal(live.settle().loadedMessages, 3, 'the first frame includes every queued startup batch');
  const { labels } = live.canvas;
  assert.ok(labels.has('1 thought · 1 tool pair'), 'the summary fits without truncation');
  assert.equal(live.tap('Agent activity', 0).previewTap, undefined);
  assert.ok(labels.has('Thinking · thought · agent-a'), [...labels.keys()].join(' / '));
  const openedPair = live.tap('▶ build · 2 messages', 1);
  assert.equal(openedPair.previewTap, undefined, 'folded pair opens rows, not a body preview');
  assert.ok(labels.has('▼ Tool call · call · build'));
  assert.ok(labels.has('Tool result · result · build'));
  const selectedCall = live.tap('▼ Tool call · call · build', 2, 65);
  // A lazy placeholder allocated between arrivals makes the raw handle differ from the row index.
  assert.deepEqual(selectedCall.selection, { section: 4, message: 2, text: 'Tool call · call · build',
    realId: call.id, role: call.role, timestamp, parentId: thought.id });
  assert.deepEqual(selectedCall.previewTap, { id: 2, side: 'top' });
  const closedPair = live.tap('▼ Tool call · call · build', 3, 0);
  assert.equal(closedPair.previewTap, undefined, 'disclosure closes the pair without previewing the call');
  assert.ok(labels.has('▶ build · 2 messages'));
});

test('graph-layout-worker applies session-only overrides and guards lazy loads independently of selection', async (t) => {
  const live = await worker(t, 'lazy');
  const requests = () => live.messages.filter(({ type }) => type === 'load-region');
  const tip = header('tip', 'missing', { childCount: 1, sessions: [{ id: 's', title: 'Page title' }] });
  live.start([tip]);
  await live.backend;
  live.settle();
  assert.ok(live.canvas.labels.has('Page title'));
  live.append([], [{ id: 's', title: 'Live title', head: tip.id }]);
  live.settle();
  assert.ok(live.canvas.labels.has('Live title'));
  assert.ok(!live.canvas.labels.has('Page title'));
  const session = live.tap('Live title', 1);
  assert.equal(session.selection.text, 'Live title');
  assert.equal(session.selection.realId, undefined);
  assert.equal(session.navigation, null);
  assert.equal(session.previewTap, undefined);
  assert.deepEqual(requests(), []);

  const head = live.tap('Load older messages', 2);
  assert.equal(head.previewTap, undefined);
  assert.ok(live.canvas.labels.has('Loading…'));
  const [first] = requests();
  assert.deepEqual([first.kind, first.id], ['head', 'missing']);
  live.tap('Load older messages', 3);
  assert.equal(requests().length, 1, 'a pending request cannot be triggered twice');
  live.tap('Live title', 4);
  assert.ok(live.canvas.labels.has('Loading…'), 'changing selection does not clear a pending card');
  live.finishLoad(first, false);
  live.settle();
  assert.ok(live.canvas.labels.has('Retry'));
  live.tap('Retry', 5);
  const [, retry] = requests();
  assert.deepEqual([retry.kind, retry.id], ['head', 'missing']);
  assert.notEqual(first.request, retry.request);
  live.finishLoad(first, false);
  assert.equal(live.scheduled, false, 'a stale result cannot change a newer attempt');

  live.append([header('missing', null, { agentId: 'hydrated' })]);
  live.finishLoad(retry, true);
  const hydrated = live.tap('Load older messages', 6);
  assert.equal(requests().length, 2, 'a tap on stale geometry cannot reload an already hydrated target');
  assert.equal(hydrated.hasUnknownParents, false);
  assert.ok(live.canvas.labels.has('assistant · hydrated'));
  assert.ok(!live.canvas.labels.has('Load older messages'));
  assert.ok(!live.canvas.labels.has('Loading…'));
  live.finishLoad(retry, false);
  assert.equal(live.scheduled, false, 'a late result cannot mutate the hydrated card at the same handle');

  const branch = live.tap('Load branches', 7);
  assert.equal(branch.previewTap, undefined);
  const branchLoad = requests().at(-1);
  assert.deepEqual([branchLoad.kind, branchLoad.id], ['parent', tip.id]);
  live.finishLoad(branchLoad, true);
  live.settle();
  assert.ok(live.canvas.labels.has('1 unloaded branch'), 'a surviving card returns to idle after a successful partial load');
  assert.ok(!live.canvas.labels.has('Loading…'));
});

test('graph-layout-worker frames the first populated graph after a blank frame', async (t) => {
  const live = await worker(t, 'initial-frame');
  live.start([]);
  await live.backend;
  assert.equal(live.settle().zoom, 100);
  assert.equal(live.canvas.labels.size, 0);

  live.append([header('tip', null, { sessions: [{ id: 's', title: 'Session title' }] })]);
  assert.equal(live.settle().zoom, 106);
  const session = live.canvas.labels.get('Session title');
  assert.ok(session && session.x >= 0 && session.x < 1500 && session.y >= 0 && session.y < 670,
    'the initial camera shows the session');
});

test('graph-layout-worker starts empty, projects large appends and keeps reserved parent handles at capacity', async (t) => {
  const live = await worker(t, 'capacity');
  live.start([]);
  await live.backend;
  const empty = live.settle();
  assert.deepEqual(empty, { type: 'status', zoom: 100, mode: 1, expanded: 0,
    loadedMessages: 0, hasUnknownParents: false, selection: null, navigation: null });

  const firstBatchSize = DELTA_CAPACITY + 1;
  const history = (from, until) => Array.from({ length: until - from }, (_, index) => {
    const n = from + index;
    return header(`id-${n}`, `id-${n + 1}`, { timestamp: new Date(Date.UTC(2026, 6, 7) - n * 1000).toISOString() });
  });
  live.append(history(0, firstBatchSize));
  assert.equal(live.settle().loadedMessages, firstBatchSize);
  live.append(history(firstBatchSize, SECTION_CAPACITY - 1));
  const full = live.settle();
  assert.equal(full.loadedMessages, SECTION_CAPACITY - 1);
  assert.equal(full.hasUnknownParents, true);

  const last = header(`id-${SECTION_CAPACITY - 1}`, null, { timestamp: '2026-07-01T00:00:00Z' });
  live.append([last, header('overflow', null, { timestamp: '2026-06-30T00:00:00Z' })]);
  assert.deepEqual(live.messages.at(-1), { type: 'capacity' });
  assert.equal(live.scheduled, false);
  assert.deepEqual(live.settle(), full, 'the overflowing append leaves the existing graph untouched');
  live.append([last]);
  const hydrated = live.settle();
  assert.equal(hydrated.loadedMessages, SECTION_CAPACITY);
  assert.equal(hydrated.hasUnknownParents, false);
  live.input(ACTION.focus, 1);
  assert.deepEqual(live.settle().selection, { section: SECTION_CAPACITY - 1, message: -1,
    text: 'assistant · agent-a', realId: last.id, parentId: null, role: last.role, timestamp: last.timestamp });
});
