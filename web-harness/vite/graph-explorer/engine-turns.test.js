import { readFile } from 'node:fs/promises';
import assert from 'node:assert/strict';
import test from 'node:test';
import { ACTION, createEngine, STRIDE } from './engine.js';

const bytes = await readFile(new URL('./engine.wasm', import.meta.url));
const exchange = (handle, parent, { turn = -1, kind = 0, ids = [handle] } = {}) => ({
  handle, parent, turn, kind, tip: false, recency: handle < 100 ? handle : 0,
  messages: ids.map((id, i) => ({ id, parent: ids[i - 1] ?? parent })),
});
const projection = {
  live: true, partners: new Map(),
  exchanges: [
    exchange(400, 30, { kind: 3 }), exchange(55, 40, { turn: 40 }), exchange(3, -1),
    exchange(20, 10, { turn: 10 }), exchange(500, 30, { kind: 4 }),
    exchange(30, 20, { turn: 10 }), exchange(900, 30),
    exchange(10, 3, { turn: 10 }), exchange(40, 30, { turn: 40 }),
  ],
};

function settle(engine) {
  for (let i = 0; i < 160; i++) {
    const frame = engine.frame(16);
    if (!frame?.more) return frame;
  }
  assert.fail('Blood did not converge');
}

function instances(buffer) {
  return Array.from({ length: buffer.length / STRIDE }, (_, i) => [...buffer.slice(i * STRIDE, (i + 1) * STRIDE)]);
}

function findLabel(frame, id) {
  return instances(frame.labels).find((entry) => entry[8] === id);
}

function label(frame, id) {
  const instance = findLabel(frame, id);
  assert.ok(instance, `atlas label ${id} is visible`);
  return instance;
}

function click(engine, frame, id) {
  const [x, y] = label(frame, id);
  engine.input(ACTION.activate, x + 24 * frame.status.zoom, y + 6 * frame.status.zoom);
}

function clickTurnDisclosure(engine, frame, id, folded) {
  const [x, y] = label(frame, id);
  const { zoom } = frame.status;
  const hasStroke = (dx, dy, w, h) => instances(frame.shapes).some(([left, top, width, height]) =>
    near(left, x + dx * zoom) && near(top, y + dy * zoom) && near(width, w * zoom) && near(height, h * zoom));
  assert.ok(hasStroke(-18, 21.3, 10, 1.4), 'turn disclosure has a horizontal stroke');
  assert.equal(hasStroke(-13.7, 17, 1.4, 10), folded, 'only a folded turn draws a plus');
  assert.equal(engine.input(ACTION.activate, x - 13 * zoom, y + 22 * zoom), false);
}

function zoomAt(engine, frame, zoom, id) {
  const [x, y] = label(frame, id);
  engine.input(ACTION.zoom, x + 24 * frame.status.zoom, y + 6 * frame.status.zoom, zoom / frame.status.zoom);
  return settle(engine);
}

const near = (a, b) => Math.abs(a - b) < 0.02;

test('live Overview contracts each turn, retains terminal attachments, and unfolds on activation', async () => {
  const engine = await createEngine(bytes, 1540, 820, false);
  assert.equal(engine.project(projection, true), projection.exchanges.length);
  engine.input(ACTION.fit);
  const fitted = settle(engine);
  assert.equal(fitted.status.expanded, 0, 'Fit does not auto-open section bodies');
  label(fitted, 55 * 6);
  assert.equal(findLabel(fitted, 30 * 6), undefined);
  click(engine, fitted, 65);
  click(engine, settle(engine), 30 * 6);
  const before = settle(engine);
  const [memberX, memberY] = label(before, 30 * 6);
  const originalSpan = (label(before, 40 * 6)[1] - label(before, 10 * 6)[1]) / before.status.zoom;
  engine.input(ACTION.mode, 0);
  let frame = settle(engine);
  assert.equal(frame.status.section, 10);
  const [leaderX, leaderY] = label(frame, 10 * 6 + 5);
  assert.ok(near(memberX, leaderX) && near(memberY, leaderY), 'the folded leader anchors the focused member');

  engine.input(ACTION.fit);
  frame = settle(engine);
  assert.equal(frame.status.expanded, 0);
  assert.deepEqual(instances(frame.labels).map((entry) => entry[8]).sort((a, b) => a - b),
    [18, 19, 65, 245, 2400, 2401, 3000, 3001, 5400, 5401, 150010, 150040]);
  const { zoom } = frame.status;
  const [x, y] = label(frame, 65);
  assert.ok(near(y - label(frame, 18)[1], 86 * zoom), 'the leader follows its real parent');
  for (const id of [245, 2400, 3000, 5400]) {
    const [childX, childY] = label(frame, id);
    assert.ok(near(childY - y, 86 * zoom), 'the terminal children follow the folded card without holes');
    if (id === 245) continue;
    assert.ok(instances(frame.shapes).some(([left, top, w, h]) =>
      near(left, Math.min(x, childX) + 111 * zoom) && near(top, childY - 22 * zoom) &&
      near(w, Math.abs(x - childX) + 2 * zoom) && near(h, 2 * zoom)), `elbow joins the leader to ${id}`);
  }
  engine.input(ACTION.focus, 1);
  frame = settle(engine);
  assert.equal(frame.status.section, 900, 'keyboard focus skips the folded members');
  click(engine, frame, 2400);
  frame = settle(engine);
  assert.equal(frame.status.section, 400);
  assert.equal(engine.takeLoad(), -1);
  click(engine, frame, 3000);
  assert.equal(engine.takeLoad(), 500, 'the attached lazy header still requests its real handle');
  assert.equal(engine.takeLoad(), -1);
  click(engine, settle(engine), 65);
  frame = settle(engine);
  assert.equal(frame.status.mode, 1);
  assert.equal(frame.status.section, 10);
  engine.input(ACTION.fit);
  frame = settle(engine);
  for (const { handle } of projection.exchanges) label(frame, handle * 6);
  assert.equal(instances(frame.labels).some((entry) => entry[8] >= 150000), false);
  assert.ok(near(label(frame, 40 * 6)[1] - label(frame, 10 * 6)[1], originalSpan * frame.status.zoom),
    'unfolding restores real ranks and the open member');
});

test('tiny live Overview renders bars, distinct pointers and a visible fork marker without labels', async () => {
  const engine = await createEngine(bytes, 1540, 820, true);
  engine.project(projection, true);
  engine.input(ACTION.mode, 0);
  engine.input(ACTION.fit);
  const fitted = settle(engine);
  engine.input(ACTION.zoom, -1, -1, 0.34 / fitted.status.zoom);
  const frame = settle(engine);
  assert.ok(frame.status.zoom < 0.42);
  assert.equal(frame.labels.length, 0);
  const marks = instances(frame.shapes).filter((entry) => entry[8] > 0);
  const { zoom } = frame.status;
  assert.equal(marks.filter((entry) => near(entry[2], 156 * zoom)).length, 2, 'one bar per turn');
  const pointers = marks.filter((entry) => near(entry[2], 28 * zoom));
  assert.equal(pointers.length, 2);
  assert.notDeepEqual(pointers[0].slice(4, 8), pointers[1].slice(4, 8), 'session and lazy inks differ');
  assert.ok(marks.some((entry) => near(entry[2], 2.5) && near(entry[3], 2.5)), 'the terminal fork stays marked');
  assert.equal(instances(frame.shapes).some((entry) => entry[2] < 1 || entry[3] < 1), false);
});

test('live Hybrid zoom targets one turn, section, and nested pair with separate hysteresis', async () => {
  const engine = await createEngine(bytes, 1800, 1600, false);
  const activity = exchange(20, 10, { kind: 2, turn: 10, ids: [16, 17, 20] });
  const standalone = exchange(70, 55, { kind: 2 });
  const snapshot = {
    ...projection,
    exchanges: [...projection.exchanges.map((entry) => entry.handle === 20 ? activity : entry), standalone],
    partners: new Map([[16, 17], [17, 16]]),
  };
  engine.project(snapshot, true);
  let frame = settle(engine);
  label(frame, 65);
  label(frame, 55 * 6);
  assert.equal(frame.status.expanded, 0);

  frame = zoomAt(engine, frame, 0.80, 65);
  frame = zoomAt(engine, frame, 0.90, 65);
  label(frame, 30 * 6);
  label(frame, 245);
  assert.equal(findLabel(frame, 55 * 6), undefined);
  assert.equal(frame.status.expanded, 0, 'revealing a turn does not open its member bodies');

  frame = zoomAt(engine, frame, 1.36, 20 * 6);
  assert.equal(frame.status.expanded, 1);
  label(frame, 16 * 6 + 3);
  frame = zoomAt(engine, frame, 1.20, 20 * 6);
  label(frame, 16 * 6 + 3);
  frame = zoomAt(engine, frame, 1.10, 20 * 6);
  assert.equal(frame.status.expanded, 0);
  label(frame, 30 * 6);

  frame = zoomAt(engine, frame, 1.75, 20 * 6);
  label(frame, 16 * 6 + 3);
  frame = zoomAt(engine, frame, 1.91, 20 * 6);
  assert.equal(frame.status.expanded, 1);
  label(frame, 16 * 6 + 4);
  label(frame, 17 * 6 + 2);
  frame = zoomAt(engine, frame, 1.72, 20 * 6);
  label(frame, 17 * 6 + 2);
  frame = zoomAt(engine, frame, 1.60, 20 * 6);
  assert.equal(frame.status.expanded, 1);
  label(frame, 16 * 6 + 3);
  frame = zoomAt(engine, frame, 0.75, 20 * 6);
  const [memberX, memberY] = label(frame, 20 * 6);
  frame = zoomAt(engine, frame, 0.66, 20 * 6);
  const [leaderX, leaderY] = label(frame, 65);
  assert.ok(near(leaderX + 24 * frame.status.zoom, memberX + 24 * 0.75) &&
    near(leaderY + 6 * frame.status.zoom, memberY + 6 * 0.75), 'the folded leader stays under the pointer');
  assert.equal(findLabel(frame, 20 * 6), undefined);

  frame = zoomAt(engine, frame, 0.34, 65);
  assert.equal(frame.status.mode, 1, 'compact markers do not switch out of Hybrid');
  assert.equal(frame.labels.length, 0);
  assert.equal(instances(frame.shapes).filter((entry) => entry[8] > 0 && near(entry[2], 156 * frame.status.zoom)).length, 2);
  engine.input(ACTION.zoom, -1, -1, 0.51 / frame.status.zoom);
  frame = zoomAt(engine, settle(engine), 1.38, 70 * 6);
  assert.equal(frame.status.expanded, 1);
  label(frame, 70 * 6 + 2);
  label(frame, 65);
  label(frame, 245);

  frame = zoomAt(engine, frame, 1.45, 65);
  frame = zoomAt(engine, frame, 1.50, 20 * 6);
  click(engine, frame, 16 * 6 + 3);
  frame = zoomAt(engine, settle(engine), 0.52, 20 * 6);
  label(frame, 20 * 6);
  assert.equal(findLabel(frame, 65), undefined, 'opening a folded pair keeps its containing turn open');
  frame = zoomAt(engine, frame, 1.50, 20 * 6);
  label(frame, 17 * 6 + 2);
  const [pairX, pairY] = label(frame, 16 * 6 + 4);
  engine.input(ACTION.activate, pairX, pairY + 6 * frame.status.zoom);
  frame = zoomAt(engine, settle(engine), 2.00, 20 * 6);
  label(frame, 16 * 6 + 3);
  assert.equal(findLabel(frame, 17 * 6 + 2), undefined, 'a manual pair fold wins over auto-zoom');
  click(engine, frame, 20 * 6);
  frame = zoomAt(engine, settle(engine), 2.10, 20 * 6);
  assert.equal(frame.status.expanded, 0, 'a manual section fold wins over auto-zoom');
});

test('live Hybrid keeps a selected raw row through zoom-out and append, and resets local turn overrides', async () => {
  const engine = await createEngine(bytes, 1800, 1600, true);
  const snapshot = {
    ...projection,
    exchanges: projection.exchanges.map((entry) => entry.handle === 20 ?
      exchange(20, 10, { kind: 2, turn: 10, ids: [16, 17, 20] }) : entry),
    partners: new Map([[16, 17], [17, 16]]),
  };
  engine.project(snapshot, true);
  let frame = zoomAt(engine, settle(engine), 1.39, 65);
  frame = zoomAt(engine, frame, 1.93, 20 * 6);
  click(engine, frame, 17 * 6 + 2);
  frame = zoomAt(engine, settle(engine), 0.50, 20 * 6);
  assert.equal(frame.status.message, 17);
  label(frame, 17 * 6 + 2);
  const { zoom } = frame.status;
  const [rowX, rowY] = label(frame, 17 * 6 + 2);
  assert.equal(engine.project({ ...snapshot, exchanges: [...snapshot.exchanges, exchange(56, 55, { turn: 40 })] }), 1);
  frame = settle(engine);
  assert.equal(frame.status.zoom, zoom);
  assert.equal(frame.status.message, 17);
  const [nextX, nextY] = label(frame, 17 * 6 + 2);
  assert.ok(near(nextX, rowX) && near(nextY, rowY));

  click(engine, frame, 245);
  frame = settle(engine);
  assert.equal(frame.status.mode, 1);
  assert.equal(frame.status.section, 40);
  label(frame, 56 * 6);
  label(frame, 65);
  click(engine, frame, 65);
  label(settle(engine), 20 * 6);
  engine.input(ACTION.reset);
  frame = settle(engine);
  label(frame, 65);
  assert.equal(findLabel(frame, 20 * 6), undefined);
  label(frame, 56 * 6);
});

test('live turn disclosures override zoom locally and survive modes and append until Reset', async () => {
  const engine = await createEngine(bytes, 1800, 1600, true);
  engine.project(projection, true);
  let frame = settle(engine);
  clickTurnDisclosure(engine, frame, 240, false);
  frame = settle(engine);
  label(frame, 245);
  assert.equal(findLabel(frame, 55 * 6), undefined);
  frame = zoomAt(engine, frame, 1.21, 245);
  label(frame, 245);
  assert.equal(findLabel(frame, 55 * 6), undefined, 'zoom-in cannot reopen a manually closed turn');
  clickTurnDisclosure(engine, frame, 245, true);
  frame = settle(engine);
  label(frame, 55 * 6);
  clickTurnDisclosure(engine, frame, 240, false);
  frame = settle(engine);
  clickTurnDisclosure(engine, frame, 65, true);
  frame = zoomAt(engine, settle(engine), 0.52, 60);
  label(frame, 20 * 6);
  label(frame, 245);
  assert.equal(frame.status.expanded, 0, 'a turn disclosure does not open member bodies');

  engine.input(ACTION.mode, 2);
  frame = settle(engine);
  label(frame, 55 * 6);
  engine.input(ACTION.mode, 0);
  frame = settle(engine);
  label(frame, 65);
  label(frame, 245);
  engine.input(ACTION.mode, 1);
  frame = settle(engine);
  label(frame, 20 * 6);
  label(frame, 245);

  const extended = { ...projection, exchanges: [...projection.exchanges, exchange(56, 55, { turn: 40 })] };
  assert.equal(engine.project(extended), 1);
  frame = settle(engine);
  label(frame, 20 * 6);
  label(frame, 245);
  assert.equal(findLabel(frame, 56 * 6), undefined, 'a new member follows its manually closed turn');

  engine.input(ACTION.reset);
  frame = settle(engine);
  label(frame, 65);
  label(frame, 56 * 6);
});

test('live turn choices follow stable raw members through merges and splits', async () => {
  const engine = await createEngine(bytes, 1800, 1600, true);
  const first = [exchange(5, -1), exchange(10, 5, { turn: 10 }), exchange(15, 10, { turn: 10 })];
  const second = [exchange(20, 15, { turn: 20 }), exchange(30, 20, { turn: 20 })];
  const latest = [exchange(40, -1, { turn: 40 }), exchange(55, 40, { turn: 40 })];
  const snapshot = (...groups) => ({ live: true, partners: new Map(), exchanges: groups.flat() });
  engine.project(snapshot(first, second, latest), true);
  let frame = zoomAt(engine, settle(engine), 0.80, 65);
  frame = zoomAt(engine, frame, 0.94, 65);
  clickTurnDisclosure(engine, frame, 60, false);
  frame = zoomAt(engine, settle(engine), 1.10, 125);
  click(engine, frame, 20 * 6);
  frame = zoomAt(engine, settle(engine), 0.52, 20 * 6);
  label(frame, 20 * 6 + 2);
  label(frame, 30 * 6);
  assert.equal(findLabel(frame, 125), undefined, 'a member-card toggle alone pins the containing turn');

  const prepended = first.map((entry) => ({ ...entry, turn: 5 }));
  const regrouped = [exchange(21, 15, { kind: 2, turn: 5, ids: [20, 21] }), exchange(30, 21, { turn: 5 })];
  assert.equal(engine.project(snapshot(prepended, regrouped, latest)), 1);
  frame = settle(engine);
  label(frame, 21 * 6);
  label(frame, 30 * 6);
  assert.equal(findLabel(frame, 35), undefined, 'an open choice now inside another card wins the merge');

  assert.equal(engine.project(snapshot(prepended, second, latest)), 1);
  frame = zoomAt(engine, settle(engine), 1.05, 35);
  label(frame, 35);
  label(frame, 30 * 6);
  assert.equal(findLabel(frame, 15 * 6), undefined, 'the other choice follows its member to the prepended leader');
});

for (const reduced of [false, true]) {
  test(`live ACTION.turn anchors the keyboard-focused exchange with ${reduced ? 'reduced' : 'animated'} motion`, async () => {
    const engine = await createEngine(bytes, 1800, 1600, reduced);
    engine.project(projection, true);
    clickTurnDisclosure(engine, settle(engine), 65, true);
    settle(engine);
    engine.input(ACTION.focus, 1);
    const before = settle(engine);
    assert.equal(before.status.section, 20);
    const [x, y] = label(before, 20 * 6);
    const assertAnchored = (frame, id) => {
      const [nextX, nextY] = label(frame, id);
      assert.ok(near(nextX, x) && near(nextY, y), 'turn header stays at the focused screen position');
    };

    assert.equal(engine.input(ACTION.turn), false);
    let frame = engine.frame(16);
    assert.equal(frame.more, !reduced);
    assert.equal(frame.status.section, 10);
    assert.equal(findLabel(frame, 20 * 6), undefined);
    assertAnchored(frame, 65);
    if (frame.more) frame = settle(engine);
    assertAnchored(frame, 65);
    const countDisclosures = (next) => instances(next.shapes).filter(([, , w, h]) =>
      near(w, 10 * next.status.zoom) && near(h, 1.4 * next.status.zoom)).length;
    const foldedDisclosures = countDisclosures(frame);

    assert.equal(engine.input(ACTION.turn), false);
    frame = engine.frame(16);
    assert.equal(frame.more, !reduced);
    assertAnchored(frame, 60);
    if (frame.more) {
      assert.equal(findLabel(frame, 20 * 6), undefined, 'an emerging header is not yet drawn');
      assert.equal(findLabel(frame, 30 * 6), undefined);
      assert.equal(countDisclosures(frame), foldedDisclosures + 1, 'only the leader gains a disclosure');
      frame = engine.frame(38);
      assert.equal(frame.more, true);
      assert.equal(findLabel(frame, 20 * 6), undefined);
      engine.input(ACTION.activate, x + 24 * frame.status.zoom, y + 54 * frame.status.zoom);
      frame = settle(engine);
      assert.equal(frame.status.section, 10, 'an incomplete header below the leader cannot be activated');
      assertAnchored(frame, 60);
    }
    assert.ok(near(label(frame, 20 * 6)[1] - y, 86 * frame.status.zoom), 'the member settles at its real rank');
    assert.equal(frame.status.expanded, 0);
  });
}

test('live Hybrid keeps the wheel anchor when append interrupts a fold reversal', async () => {
  const engine = await createEngine(bytes, 1800, 1600, false);
  engine.project(projection, true);
  engine.input(ACTION.focus, 1);
  let frame = settle(engine);
  assert.equal(frame.status.section, 3);
  frame = zoomAt(engine, frame, 0.75, 65);
  frame = zoomAt(engine, frame, 0.90, 65);
  const [x, y] = label(frame, 20 * 6);
  const pointer = [x + 24 * frame.status.zoom, y + 6 * frame.status.zoom];
  const assertAtPointer = (next, id) => {
    const [left, top] = label(next, id);
    assert.ok(near(left + 24 * next.status.zoom, pointer[0]) && near(top + 6 * next.status.zoom, pointer[1]),
      'the leader stays under the wheel pointer');
  };

  engine.input(ACTION.zoom, ...pointer, 0.66 / frame.status.zoom);
  frame = engine.frame(16);
  assert.equal(frame.more, true);
  assertAtPointer(frame, 65);
  assert.equal(findLabel(frame, 20 * 6), undefined);
  engine.input(ACTION.zoom, ...pointer, 0.90 / frame.status.zoom);
  frame = engine.frame(16);
  assert.equal(frame.more, true);
  assertAtPointer(frame, 60);

  const extended = { ...projection, exchanges: [...projection.exchanges, exchange(56, 55, { turn: 40 })] };
  assert.equal(engine.project(extended), 1);
  frame = engine.frame(16);
  assert.equal(frame.more, true);
  assertAtPointer(frame, 60);
  frame = settle(engine);
  assertAtPointer(frame, 60);
  assert.equal(frame.status.section, 3, 'wheel and append do not transfer keyboard focus');
  for (const handle of [20, 30, 400, 500]) label(frame, handle * 6);
  click(engine, frame, 500 * 6);
  assert.equal(engine.takeLoad(), 500, 'the lazy attachment still activates its real handle');
  click(engine, settle(engine), 400 * 6);
  assert.equal(settle(engine).status.section, 400, 'the session attachment is still focusable');
});

test('live Hybrid activates only drawn rows and anchors a raw selection through append during motion', async () => {
  const engine = await createEngine(bytes, 1800, 1600, false);
  const snapshot = {
    ...projection,
    exchanges: projection.exchanges.map((entry) => entry.handle === 20 ?
      exchange(20, 10, { kind: 2, turn: 10, ids: [16, 17, 20] }) : entry),
  };
  engine.project(snapshot, true);
  click(engine, settle(engine), 65);
  click(engine, settle(engine), 20 * 6);
  let frame = engine.frame(0);
  assert.equal(frame.more, true);
  const [x, y] = label(frame, 20 * 6);
  const { zoom } = frame.status;
  assert.equal(findLabel(frame, 16 * 6 + 2), undefined);
  assert.equal(engine.input(ACTION.activate, x + 24 * zoom, y + 56 * zoom), false,
    'the exposed sliver of an undrawn row cannot be selected');

  frame = engine.frame(76);
  assert.equal(frame.more, true);
  const selected = 17 * 6 + 2;
  const [rowX, rowY] = label(frame, selected);
  assert.equal(engine.input(ACTION.activate, rowX - 25 * zoom, rowY + 6 * zoom), false,
    'clicking the panel beside a row does not select it');
  assert.equal(engine.input(ACTION.activate, rowX + 24 * zoom, rowY + 27 * zoom), false,
    'clicking the gap beneath a row does not select it');
  assert.equal(engine.input(ACTION.activate, rowX + 24 * zoom, rowY + 6 * zoom), true);
  assert.equal(engine.project({ ...snapshot, exchanges: [...snapshot.exchanges, exchange(56, 55, { turn: 40 })] }), 1);
  frame = engine.frame(16);
  assert.equal(frame.more, true);
  const assertSelected = (next) => {
    assert.equal(next.status.section, 20);
    assert.equal(next.status.message, 17);
    const [nextX, nextY] = label(next, selected);
    assert.ok(near(nextX, rowX) && near(nextY, rowY), 'append keeps the selected raw row in place');
  };
  assertSelected(frame);
  frame = settle(engine);
  assertSelected(frame);

  click(engine, frame, 20 * 6);
  frame = engine.frame(0);
  assert.equal(frame.more, true);
  assert.equal(findLabel(frame, selected), undefined, 'a closing body does not retain inert rows');
  assert.equal(engine.input(ACTION.activate, rowX + 24 * zoom, rowY + 6 * zoom), false);
  assert.equal(settle(engine).status.message, -1);
});
