import { readFile } from 'node:fs/promises';
import assert from 'node:assert/strict';
import test from 'node:test';
import { ACTION, createEngine, SECTION_CAPACITY, STRIDE } from './engine.js';
import { FULL_LISBON } from './test-support/fixtures.js';
import { BUILD_PAGES, BUILD_SESSIONS, mergeLoadedMessages } from './test-support/messages.js';
import { analyzeMessages } from './test-support/semantics.js';

const bytes = await readFile(new URL('./engine.wasm', import.meta.url));

function settle(engine, inspect) {
  for (let i = 0; i < 160; i++) {
    const frame = engine.frame(16);
    if (frame) inspect?.(frame);
    if (!frame?.more) return frame;
  }
  assert.fail('Blood did not converge');
}

const titleId = (id) => 84 + id;
const rowId = (id) => 124 + id;
const pairId = (call) => 156 + call;

function atlasLabel({ labels }, id) {
  for (let i = 0; i < labels.length; i += STRIDE) {
    if (labels[i + 8] === id) return labels.slice(i, i + 4);
  }
}

function requireLabel(frame, id) {
  const label = atlasLabel(frame, id);
  assert.ok(label, `atlas label ${id} is visible`);
  return label;
}

function activateLabel(engine, frame, id, disclosure = false) {
  const [x, y, width, height] = requireLabel(frame, id);
  return engine.input(ACTION.activate, x + (disclosure ? -12 * frame.status.zoom : width / 2), y + height / 2);
}

function cardBounds({ shapes, status }) {
  const cards = [];
  for (let i = 0; i < shapes.length; i += STRIDE) {
    if (shapes[i + 2] === Math.fround(284 * status.zoom)) cards.push(shapes.slice(i, i + 4));
  }
  return cards;
}

test('semantic fit centers the build lanes on wide viewports and the latest tip on narrow viewports', async () => {
  const snapshot = analyzeMessages(mergeLoadedMessages(BUILD_PAGES[0]), BUILD_SESSIONS);
  for (const width of [719, 720, 1220]) {
    const engine = await createEngine(bytes, width, 900, false);
    engine.project(snapshot, true);
    const checkFit = (frame) => {
      const cards = cardBounds(frame).sort(([a], [b]) => a - b);
      if (width >= 720) {
        assert.equal(cards.length, 3);
        const left = cards[0][0];
        const [rightLeft, , rightWidth] = cards[2];
        const right = rightLeft + rightWidth;
        assert.ok(left >= 0 && right <= width, `all lanes fit at ${width}px`);
        assert.ok(Math.abs(left - (width - right)) < 0.01, `equal side margins at ${width}px`);
      } else {
        requireLabel(frame, rowId(24));
        const [left, , cardWidth] = cards.at(-1);
        assert.ok(Math.abs(left + cardWidth / 2 - width / 2) < 0.01, 'latest card is centered');
      }
    };
    checkFit(settle(engine));
    engine.input(ACTION.pan, 91, -73);
    engine.input(ACTION.reset);
    checkFit(settle(engine));
  }
});

test('project anchors the selected result across newest-first build pages and legacy restart clears semantic state', async () => {
  const engine = await createEngine(bytes, 1220, 900, false, FULL_LISBON);
  const legacy = structuredClone(settle(engine));
  let loaded = mergeLoadedMessages(BUILD_PAGES[0]);
  const initial = analyzeMessages(loaded, BUILD_SESSIONS);
  assert.equal(engine.project(initial, true), 3);
  let frame = settle(engine);
  const { zoom } = frame.status;
  activateLabel(engine, frame, titleId(18));
  frame = settle(engine);
  const selected = rowId(18);
  activateLabel(engine, frame, selected);
  frame = settle(engine);
  let [rowX, rowY] = requireLabel(frame, selected);
  const checkSelected = (frame) => {
    assert.equal(frame.status.section, 19);
    assert.equal(frame.status.message, 18);
    const [x, y] = requireLabel(frame, selected);
    const drift = Math.hypot(x - rowX, y - rowY);
    assert.ok(drift <= 2, `selected result moved ${drift}px`);
  };
  checkSelected(frame);

  let panned = false;
  for (const [page, added] of BUILD_PAGES.slice(1).map((page, i) => [page, [0, 1, 1][i]])) {
    loaded = mergeLoadedMessages(page, loaded);
    const snapshot = analyzeMessages(loaded, BUILD_SESSIONS);
    assert.equal(engine.project(snapshot), added);
    frame = settle(engine, (frame) => {
      checkSelected(frame);
      if (added === 0 && frame.more && !panned) {
        engine.input(ACTION.pan, 13, -17);
        rowX += 13;
        rowY -= 17;
        panned = true;
      }
    });
    assert.deepEqual(frame.status, { zoom, mode: 1, expanded: 2, section: 19, message: 18 });
    assert.equal(engine.project(snapshot), 0);
    assert.equal(engine.frame(16), null);
  }
  assert.ok(panned, 'panned during the prepend reflow');
  engine.input(ACTION.zoom, rowX, rowY, 2);
  frame = settle(engine, checkSelected);
  assert.ok(frame.status.zoom > 1.55);
  engine.input(ACTION.zoom, rowX, rowY, 0.5);
  frame = settle(engine, checkSelected);
  assert.equal(frame.status.zoom, zoom);
  activateLabel(engine, frame, rowId(17), true);
  frame = settle(engine);
  requireLabel(frame, pairId(17));
  assert.equal(atlasLabel(frame, selected), undefined, 'explicit disclosure can still collapse the selected pair');
  assert.equal(frame.status.message, -1, 'collapsing the pair clears its selected result');

  assert.equal(engine.project(initial), 0);
  engine.input(ACTION.mode, 2);
  assert.equal(settle(engine).status.expanded, 3, 'a complete snapshot removes absent handles');
  assert.equal(engine.project(initial, true), 3);
  assert.deepEqual(settle(engine).status, { zoom, mode: 1, expanded: 1, section: -1, message: -1 });
  assert.equal(engine.restart(FULL_LISBON), FULL_LISBON.length);
  assert.deepEqual(settle(engine), legacy);
});

test('selecting another row in the same exchange refolds the pair opened by the selected result', async () => {
  const engine = await createEngine(bytes, 1220, 900, false);
  const loaded = mergeLoadedMessages(BUILD_PAGES[0]);
  engine.project(analyzeMessages(loaded, BUILD_SESSIONS), true);
  activateLabel(engine, settle(engine), titleId(18));
  activateLabel(engine, settle(engine), rowId(18));
  engine.project(analyzeMessages(mergeLoadedMessages(BUILD_PAGES[1], loaded), BUILD_SESSIONS));
  let frame = settle(engine);
  assert.equal(frame.status.message, 18);
  requireLabel(frame, rowId(17));
  requireLabel(frame, rowId(18));

  activateLabel(engine, frame, rowId(19));
  frame = settle(engine);
  assert.equal(frame.status.message, 19);
  const [x] = requireLabel(frame, titleId(16));
  const rows = [];
  for (let i = 0; i < frame.labels.length; i += STRIDE) {
    const id = frame.labels[i + 8];
    if (frame.labels[i] === x && id >= rowId(0)) rows.push(id);
  }
  assert.deepEqual(rows, [rowId(16), pairId(17), rowId(19)]);
});

test('project keeps the header anchored when the focused exchange has no selected row', async () => {
  const engine = await createEngine(bytes, 1220, 900, false);
  const loaded = mergeLoadedMessages(BUILD_PAGES[0]);
  engine.project(analyzeMessages(loaded, BUILD_SESSIONS), true);
  const frame = settle(engine);
  const title = requireLabel(frame, titleId(18));
  activateLabel(engine, frame, titleId(18));
  assert.equal(settle(engine).status.message, -1);
  engine.project(analyzeMessages(mergeLoadedMessages(BUILD_PAGES[1], loaded), BUILD_SESSIONS));
  settle(engine, (frame) => assert.deepEqual(requireLabel(frame, titleId(16)), title));
});

test('adjacent pair disclosure persists across zoom and Messages to Hybrid', async () => {
  const engine = await createEngine(bytes, 1220, 900, false);
  engine.project(analyzeMessages(mergeLoadedMessages(BUILD_PAGES[0]), BUILD_SESSIONS), true);
  let frame = settle(engine);
  const folded = pairId(22);
  const call = rowId(22);
  const result = rowId(23);

  activateLabel(engine, frame, folded, true);
  frame = settle(engine);
  const [x, y] = requireLabel(frame, call);
  requireLabel(frame, result);
  engine.input(ACTION.zoom, x, y, 2);
  frame = settle(engine);
  assert.ok(frame.status.zoom > 1.55);
  engine.input(ACTION.zoom, x, y, 0.5);
  frame = settle(engine);
  assert.ok(frame.status.zoom < 1.27);
  requireLabel(frame, result);

  engine.input(ACTION.mode, 2);
  assert.equal(settle(engine).status.mode, 2);
  engine.input(ACTION.mode, 1);
  frame = settle(engine);
  requireLabel(frame, result);

  activateLabel(engine, frame, call, true);
  frame = settle(engine);
  requireLabel(frame, folded);
  engine.input(ACTION.zoom, x, y, 2);
  frame = settle(engine);
  requireLabel(frame, folded);
  engine.input(ACTION.mode, 2);
  frame = settle(engine);
  requireLabel(frame, result);
  engine.input(ACTION.mode, 1);
  frame = settle(engine);
  requireLabel(frame, folded);
  assert.equal(atlasLabel(frame, result), undefined);
});

test('interleaved calls and results remain separate in true row order', async () => {
  const engine = await createEngine(bytes, 1220, 900, false);
  const messages = BUILD_PAGES.flat().filter(({ id }) => id <= 6);
  const snapshot = analyzeMessages(messages, BUILD_SESSIONS);
  assert.equal(snapshot.partners.get(2), 4);
  assert.equal(snapshot.partners.get(3), 5);
  assert.equal(engine.project(snapshot, true), 1);
  const frame = settle(engine);
  const ids = Array.from(frame.labels).filter((id, i) => i % STRIDE === 8 && id >= rowId(0));
  assert.deepEqual(ids, [0, 1, 2, 3, 4, 5, 6].map(rowId));
  for (let id = 1; id <= 6; id++) {
    assert.ok(requireLabel(frame, rowId(id))[1] > requireLabel(frame, rowId(id - 1))[1]);
  }
});

test('project supports the full 32 handles and validates ancestry before changing the scene', async () => {
  const engine = await createEngine(bytes, 1220, 3000, true);
  const exchange = (id, parent) => ({ handle: id, parent, tip: id === 30, messages: [{ id, parent }] });
  const exchanges = Array.from({ length: 32 }, (_, id) => exchange(id, id === 0 ? 31 : id === 31 ? 63 : id - 1));
  const snapshot = { exchanges, partners: new Map() };
  assert.equal(engine.project(snapshot, true), 32);
  const frame = settle(engine);
  const titles = exchanges.map(({ handle }) => requireLabel(frame, titleId(handle)));
  assert.ok(titles[31][1] < titles[0][1], 'layout puts the newer parent above its child');
  assert.equal(frame.status.expanded, 1);
  activateLabel(engine, frame, rowId(31));
  const selected = structuredClone(settle(engine));
  assert.equal(selected.status.section, 31);
  assert.equal(selected.status.message, 31);

  const grouped = exchanges.slice(0, -1).with(0, {
    ...exchange(0, 32), messages: [{ id: 31, parent: 32 }, { id: 0, parent: 31 }],
  });
  const invalid = [
    ['self parent', exchanges.with(31, exchange(31, 31))],
    ['parent cycle', exchanges.with(31, exchange(31, 30))],
    ['parent above 63', exchanges.with(31, exchange(31, 64))],
    ['parent below root', exchanges.with(31, exchange(31, -2))],
    ['loaded handle 32', exchanges.with(31, exchange(32, 63))],
    ['raw ID 32', grouped.with(0, { ...grouped[0], messages: [{ id: 32, parent: 32 }, { id: 0, parent: 32 }] })],
    ['too many exchanges', [...exchanges, exchange(0, -1)]],
    ['parent inside another exchange', grouped.with(1, exchange(1, 31))],
  ];
  for (const [description, candidate] of invalid) {
    assert.throws(() => engine.project({ ...snapshot, exchanges: candidate }, true), RangeError, description);
    assert.equal(engine.frame(16), null, description);
  }
  assert.equal(engine.project(snapshot), 0);
  engine.input(ACTION.pan, 0, 0);
  assert.deepEqual(settle(engine), selected, 'rejected snapshots preserve selection and geometry');

  assert.equal(engine.project({ exchanges: grouped, partners: new Map([[31, 0], [0, 31]]) }, true), 31);
  activateLabel(engine, settle(engine), titleId(31));
  requireLabel(settle(engine), pairId(31));
});

test('apply_projection rejects malformed packed indices before replacing the scene', async () => {
  const { instance: { exports: wasm } } = await WebAssembly.instantiate(bytes);
  wasm.__wasm_call_ctors();
  const scene = wasm.blood_alloc(wasm.scene_bytes(), 16);
  const stride = 4 + 8 * 3;
  const scratch = wasm.blood_alloc(stride * 4, 16);
  wasm.init(scene, 1220, 900, 1);
  const packed = new Int32Array(wasm.memory.buffer, scratch, stride);
  const valid = [24, 23, 1, 1, 24, 23, 0];
  packed.set(valid);
  assert.equal(wasm.apply_projection(scene, scratch, stride, 0), 1);
  assert.equal(wasm.apply_projection(scene, scratch, stride - 1, 1), -1);
  for (const [offset, invalid] of [[0, 32], [1, 64], [3, 9], [4, -1], [6, 1]]) {
    packed.set(valid);
    packed[offset] = invalid;
    assert.equal(wasm.apply_projection(scene, scratch, stride, 1), -2);
  }
  packed.set(valid);
  assert.equal(wasm.apply_projection(scene, scratch, stride, 0), 0, 'failed restarts leave the old snapshot intact');
});

const liveLabel = (handle, suffix = 0) => handle * 6 + suffix;
const liveExchange = (handle, parent, { kind = 0, recency = 0, tip = false, ids = [handle] } = {}) => ({
  handle, parent, kind, recency, tip, messages: ids.map((id, i) => ({ id, parent: ids[i - 1] ?? parent })),
});
const liveSnapshot = (exchanges, partners = new Map()) => ({ live: true, exchanges, partners });

function nearLabel(frame, id, [x, y]) {
  const [nextX, nextY] = requireLabel(frame, id);
  assert.ok(Math.hypot(nextX - x, nextY - y) <= 2, `label ${id} is anchored through the reflow`);
}

function hasHeaderButton(frame, id) {
  const [x, y] = requireLabel(frame, id);
  const { zoom } = frame.status;
  for (let i = 0; i < frame.shapes.length; i += STRIDE) {
    const [left, top, width, height] = frame.shapes.subarray(i, i + 4);
    if (width === Math.fround(22 * zoom) && height === width &&
        Math.hypot(left - (x + 218 * zoom), top - (y + 11 * zoom)) < 0.1) return true;
  }
  return false;
}

test('live projection frames sparse recency and session cards, and emits one load per lazy action', async () => {
  const engine = await createEngine(bytes, 1050, 400, false);
  const history = Array.from({ length: 40 }, (_, i) => liveExchange(100 + i * 6, i ? 94 + i * 6 : -1));
  const latest = liveExchange(30, history.at(-1).handle, { recency: Number.MAX_SAFE_INTEGER, tip: true });
  const session = liveExchange(21_000, latest.handle, { kind: 3 });
  const lazy = liveExchange(24_999, latest.handle, { kind: 4 });
  const snapshot = liveSnapshot([...history, latest, session, lazy]);
  assert.equal(engine.project(snapshot, true), 43);
  let frame = settle(engine);
  assert.equal(frame.status.expanded, 1);
  requireLabel(frame, liveLabel(latest.handle, 2));
  const summaries = [session, lazy, latest].map(({ handle }) => {
    for (let i = 0; i < frame.labels.length; i += STRIDE) {
      if (frame.labels[i + 8] === liveLabel(handle, 1)) return [...frame.labels.slice(i + 4, i + 8)];
    }
    assert.fail(`missing summary for ${handle}`);
  });
  assert.equal(new Set(summaries.map((ink) => ink.join(','))).size, 3, 'session, lazy and message style inks differ');
  assert.ok(hasHeaderButton(frame, liveLabel(latest.handle)));
  for (const { handle } of [session, lazy]) {
    const id = liveLabel(handle);
    const [, y] = requireLabel(frame, id);
    assert.ok(y > requireLabel(frame, liveLabel(latest.handle))[1]);
    assert.ok(y + 50 * frame.status.zoom < 400, 'attached header stays in the initial viewport');
    assert.equal(hasHeaderButton(frame, id), false);
    assert.equal(atlasLabel(frame, liveLabel(handle, 2)), undefined);
  }
  assert.equal(activateLabel(engine, frame, liveLabel(session.handle)), false);
  assert.equal(settle(engine).status.section, session.handle);
  engine.input(ACTION.toggle);
  assert.equal(settle(engine).status.message, -1);
  assert.equal(engine.takeLoad(), -1);
  engine.input(ACTION.mode, 2);
  frame = settle(engine);
  assert.equal(frame.status.expanded, history.length + 1, 'virtual cards never acquire bodies in Messages mode');
  assert.equal(activateLabel(engine, frame, liveLabel(lazy.handle)), false);
  assert.equal(engine.takeLoad(), lazy.handle);
  assert.equal(engine.takeLoad(), -1);
  frame = settle(engine);
  assert.equal(frame.status.section, lazy.handle);
  assert.equal(frame.status.message, -1);
  engine.input(ACTION.toggle);
  assert.equal(engine.takeLoad(), lazy.handle);
  assert.equal(engine.takeLoad(), -1);
  const clicked = requireLabel(settle(engine), liveLabel(lazy.handle));

  const hydrated = liveExchange(lazy.handle, latest.handle, { recency: 1 });
  assert.equal(engine.project(liveSnapshot([liveExchange(1, -1), ...history.with(0, liveExchange(100, 1)), latest, session, hydrated])), 1);
  frame = settle(engine, (next) => nearLabel(next, liveLabel(lazy.handle), clicked));
  assert.equal(frame.status.section, lazy.handle);
  assert.equal(frame.status.message, -1);
  assert.equal(engine.takeLoad(), -1);
});

test('live replacement keeps a surviving child at the removed lazy parent anchor', async () => {
  const engine = await createEngine(bytes, 1050, 400, false);
  const lazy = liveExchange(24_999, -1, { kind: 4 });
  const child = liveExchange(500, lazy.handle, { recency: 1 });
  engine.project(liveSnapshot([lazy, child]), true);
  let frame = settle(engine);
  const clicked = requireLabel(frame, liveLabel(lazy.handle));
  activateLabel(engine, frame, liveLabel(lazy.handle));
  assert.equal(engine.takeLoad(), lazy.handle);
  settle(engine);
  engine.project(liveSnapshot([liveExchange(child.handle, 87, { recency: 1 }), liveExchange(87, -1)]));
  frame = settle(engine, (next) => nearLabel(next, liveLabel(child.handle), clicked));
  assert.equal(frame.status.section, child.handle);
  assert.equal(frame.status.message, -1);
  assert.equal(atlasLabel(frame, liveLabel(lazy.handle)), undefined);
});

test('live standalone pairs open as a unit and activity disclosures survive selected-row regrouping', async () => {
  const engine = await createEngine(bytes, 1050, 600, false);
  const root = liveExchange(3, -1, { recency: 1 });
  const pair = liveExchange(220, root.handle, { kind: 1, recency: 4, ids: [219, 220] });
  const activity = liveExchange(811, 220, { kind: 2, recency: 3, ids: [809, 810, 811] });
  const pairPartners = new Map([[809, 810], [810, 809]]);
  const snapshot = liveSnapshot([activity, root, pair], pairPartners);
  assert.equal(engine.project(snapshot, true), 3);
  let frame = settle(engine);
  assert.equal(frame.status.expanded, 0, 'the latest standalone pair does not auto-expand');
  assert.equal(atlasLabel(frame, liveLabel(219, 2)), undefined);
  const [x, y] = requireLabel(frame, liveLabel(pair.handle));
  engine.input(ACTION.zoom, x + 70, y + 10, 2);
  frame = settle(engine);
  requireLabel(frame, liveLabel(219, 2));
  requireLabel(frame, liveLabel(220, 2));
  engine.input(ACTION.zoom, x + 70, y + 10, 0.5);
  frame = settle(engine);
  assert.equal(frame.status.expanded, 0);
  assert.equal(activateLabel(engine, frame, liveLabel(pair.handle)), false);
  frame = settle(engine);
  requireLabel(frame, liveLabel(219, 2));
  assert.equal(atlasLabel(frame, liveLabel(219, 4)), undefined, 'standalone pairs have no nested disclosure');
  assert.equal(activateLabel(engine, frame, liveLabel(220, 2)), true);
  frame = settle(engine);
  const selected = requireLabel(frame, liveLabel(220, 2));

  const regrouped = liveExchange(811, root.handle, { kind: 2, recency: 4, ids: [219, 220, 809, 810, 811] });
  const partners = new Map([...pairPartners, [219, 220], [220, 219]]);
  assert.equal(engine.project(liveSnapshot([root, regrouped], partners)), 0);
  frame = settle(engine, (next) => nearLabel(next, liveLabel(220, 2), selected));
  assert.equal(frame.status.section, regrouped.handle);
  assert.equal(frame.status.message, 220);
  requireLabel(frame, liveLabel(219, 4));
  requireLabel(frame, liveLabel(809, 3));
  assert.equal(activateLabel(engine, frame, liveLabel(809, 3), true), false);
  frame = settle(engine);
  requireLabel(frame, liveLabel(809, 4));
  requireLabel(frame, liveLabel(810, 2));

  const extended = liveExchange(811, root.handle, { kind: 2, recency: 5, ids: [8, 9, 10, 219, 220, 809, 810, 811] });
  assert.equal(engine.project(liveSnapshot([extended, root], partners)), 0);
  frame = settle(engine, (next) => nearLabel(next, liveLabel(220, 2), selected));
  requireLabel(frame, liveLabel(809, 4));
  requireLabel(frame, liveLabel(810, 2));
  assert.equal(engine.project(liveSnapshot([root, extended], partners)), 0);
  assert.equal(engine.frame(16), null, 'identical replay is independent of snapshot order');
  engine.input(ACTION.focus, -1);
  frame = settle(engine);
  assert.equal(frame.status.message, -1);
  assert.equal(frame.status.expanded, 1, 'the explicitly opened card stays open under its new terminal');
  requireLabel(frame, liveLabel(809, 4));
  engine.input(ACTION.reset);
  assert.equal(settle(engine).status.expanded, 0, 'the latest activity group also defaults to collapsed');
});

test('live projection rejects malformed turn membership before replacing the scene', async () => {
  const engine = await createEngine(bytes, 800, 510, true);
  const leader = { ...liveExchange(0, -1), turn: 0 };
  const member = { ...liveExchange(4, 0), turn: 0 };
  const snapshot = liveSnapshot([member, leader]);
  assert.equal(engine.project(snapshot, true), 2);
  settle(engine);

  const invalid = [
    ['nonnumeric turn', [leader, { ...member, turn: '0' }]],
    ['below the no-turn sentinel', [leader, { ...member, turn: -2 }]],
    ['above the handle range', [leader, { ...member, turn: SECTION_CAPACITY }]],
    ['missing leader', [member]],
    ['leader does not name itself', [liveExchange(0, -1), member]],
    ['leader is not normal', [{ ...leader, kind: 2 }, member]],
    ['leader has multiple rows', [{ ...liveExchange(0, -1, { ids: [1, 0] }), turn: 0 }, member]],
    ['parent is not a member', [leader, liveExchange(2, 0), { ...liveExchange(4, 2), turn: 0 }]],
    ['session is a member', [leader, { ...member, kind: 3 }]],
    ['lazy card is a member', [leader, { ...member, kind: 4 }]],
    ['intermediate tip', [{ ...leader, tip: true }, member]],
    ['fork within the turn', [leader, member, { ...liveExchange(5, 0), turn: 0 }]],
    ['intermediate lazy attachment', [leader, member, liveExchange(5, 0, { kind: 4 })]],
    ['intermediate session attachment', [leader, member, liveExchange(5, 0, { kind: 3 })]],
  ];
  for (const [description, candidate] of invalid) {
    assert.throws(() => engine.project(liveSnapshot(candidate), true), RangeError, description);
    assert.equal(engine.frame(16), null, description);
  }
  assert.equal(engine.project(snapshot), 0);
  assert.equal(engine.frame(16), null, 'failed replacements preserve the committed turn');
});

test('live projection replays turn-only changes and allows terminal forks and attachments', async () => {
  const engine = await createEngine(bytes, 800, 510, true);
  const exchanges = [
    liveExchange(6, 4, { kind: 3 }),
    { ...liveExchange(4, 0, { kind: 1, ids: [3, 4], tip: true }), turn: 0 },
    liveExchange(5, 4),
    { ...liveExchange(0, -1), turn: 0 },
    liveExchange(7, 4, { kind: 4 }),
  ];
  const snapshot = liveSnapshot(exchanges);
  const withoutTurn = liveSnapshot(exchanges.map(({ turn, ...exchange }) => exchange));
  assert.equal(engine.project(snapshot, true), exchanges.length);
  settle(engine);
  for (const [changed, replay] of [[withoutTurn, withoutTurn], [snapshot, liveSnapshot(exchanges.toReversed())]]) {
    assert.equal(engine.project(changed), 0, 'turn-only changes do not admit handles');
    assert.ok(settle(engine), 'turn-only changes are committed, not treated as identical replay');
    assert.equal(engine.project(replay), 0);
    assert.equal(engine.frame(16), null, 'identical replay does not reflow');
  }
});

test('live projection accepts 25,000 handles and rejects invalid replacements atomically', async () => {
  const engine = await createEngine(bytes, 800, 510, true);
  const exchanges = Array.from({ length: SECTION_CAPACITY }, (_, handle) => liveExchange(handle, handle - 1, { recency: handle }));
  const snapshot = liveSnapshot(exchanges);
  assert.equal(engine.project(snapshot, true), SECTION_CAPACITY);
  let frame = settle(engine);
  const highest = SECTION_CAPACITY - 1;
  assert.equal(activateLabel(engine, frame, liveLabel(highest, 2)), true);
  frame = structuredClone(settle(engine));
  const last = exchanges[highest];
  for (const candidate of [
    exchanges.with(highest, { ...last, kind: 5 }),
    exchanges.with(highest, { ...last, recency: -1 }),
    exchanges.with(highest, liveExchange(highest, highest)),
    exchanges.with(highest, liveExchange(highest, SECTION_CAPACITY)),
    exchanges.with(highest, liveExchange(highest, highest - 2, { ids: [highest - 1, highest] })),
    exchanges.with(highest, { ...last, messages: Array(9).fill(last.messages[0]) }),
    exchanges.with(0, liveExchange(0, highest)),
    [...exchanges, liveExchange(0, -1)],
  ]) {
    assert.throws(() => engine.project(liveSnapshot(candidate), true), RangeError);
    assert.equal(engine.frame(16), null);
  }
  assert.equal(engine.project(snapshot), 0);
  engine.input(ACTION.pan, 0, 0);
  assert.deepEqual(settle(engine), frame);
});
