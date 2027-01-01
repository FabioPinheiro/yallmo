import { readFile } from 'node:fs/promises';
import assert from 'node:assert/strict';
import test from 'node:test';
import { ACTION, createEngine, SECTION_CAPACITY, STRIDE } from './engine.js';

const bytes = await readFile(new URL('./engine.wasm', import.meta.url));
const exchange = (handle, parent, { turn = -1, kind = 0, ids = [handle], recency = handle } = {}) => ({
  handle, parent, turn, kind, tip: false, recency,
  messages: ids.map((id, i) => ({ id, parent: ids[i - 1] ?? parent })),
});
const snapshot = (exchanges, partners = []) => ({ live: true, exchanges, partners: new Map(partners) });

function settle(engine) {
  for (let i = 0; i < 160; i++) {
    const frame = engine.frame(16);
    if (!frame?.more) return frame;
  }
  assert.fail('Blood did not converge');
}

function findLabel(frame, handle, suffix = 0) {
  for (let i = 0; i < frame.labels.length; i += STRIDE) {
    if (frame.labels[i + 8] === handle * 6 + suffix) return frame.labels.slice(i, i + STRIDE);
  }
}

function label(frame, handle, suffix) {
  const entry = findLabel(frame, handle, suffix);
  assert.ok(entry, `label ${handle}:${suffix ?? 0} is visible`);
  return entry;
}

function click(engine, frame, handle, suffix, dx = 24) {
  const [x, y] = label(frame, handle, suffix);
  const { zoom } = frame.status;
  assert.equal(engine.input(ACTION.activate, x + dx * zoom, y + 6 * zoom), false);
  return settle(engine);
}

function jump(engine, handle) {
  assert.equal(engine.input(ACTION.jump, handle), false, 'navigation does not activate a body');
  assert.equal(engine.takeLoad(), -1, 'navigation does not request a load');
  const frame = engine.frame(16);
  assert.equal(frame.more, false, 'the jump snaps to its final position');
  assert.equal(frame.status.mode, 1);
  return frame;
}

const near = (a, b) => Math.abs(a - b) < 0.02;

test('live ACTION.jump frames an offscreen raw row and context from tiny Overview', async () => {
  const width = 330;
  const height = 375;
  const engine = await createEngine(bytes, width, height, false);
  engine.project(snapshot(Array.from({ length: 36 }, (_, i) => exchange(i, i - 1))), true);
  engine.input(ACTION.mode, 0);
  engine.input(ACTION.zoom, -1, -1, 0.0001);
  engine.input(ACTION.pan, 12000, -18000);
  const before = settle(engine);
  assert.ok(before.status.zoom < 0.42);
  assert.equal(before.labels.length, 0);

  const frame = jump(engine, 5);
  const { zoom, section, message } = frame.status;
  assert.deepEqual([section, message], [5, 5]);
  assert.ok(zoom >= 0.9 && zoom <= 1.25);
  const [x, y, w, h] = label(frame, 5, 2);
  assert.ok(near(x + 112 * zoom, width / 2));
  assert.ok(near(y + h / 2, height / 2));
  assert.ok(x >= 0 && x + w <= width && y >= 0 && y + h <= height);
  label(frame, 4);
  label(frame, 6);
  assert.equal(engine.frame(16), null);

  engine.input(ACTION.resize, 140, 115);
  const [smallX, smallY, smallW, smallH] = label(jump(engine, 6), 6, 2);
  assert.ok(smallX >= 0 && smallX + smallW <= 140 && smallY >= 0 && smallY + smallH <= 115);
});

test('live ACTION.jump temporarily reveals a manually folded turn, card and activity pair', async () => {
  const engine = await createEngine(bytes, 1200, 1100, false);
  const partners = [[16, 17], [17, 16], [18, 19], [19, 18]];
  engine.project(snapshot([
    exchange(5, -1), exchange(10, 5, { turn: 10 }),
    exchange(20, 10, { kind: 2, turn: 10, ids: [16, 17, 18, 19, 20] }),
    exchange(30, 20, { turn: 10, recency: 100 }),
    exchange(40, 30, { turn: 40 }), exchange(55, 40, { turn: 40 }),
    exchange(70, -1, { turn: 70 }), exchange(80, 70, { turn: 70 }),
  ], partners), true);
  let frame = settle(engine);
  frame = click(engine, frame, 20);
  frame = click(engine, frame, 16, 3);
  frame = click(engine, frame, 16, 4, 4);
  label(frame, 16, 3);
  frame = click(engine, frame, 20);
  assert.equal(findLabel(frame, 16, 3), undefined);
  frame = click(engine, frame, 10, 0, -13);
  label(frame, 10, 5);
  assert.equal(findLabel(frame, 20), undefined);
  frame = click(engine, frame, 70, 5);
  label(frame, 80);

  engine.input(ACTION.mode, 2);
  assert.equal(settle(engine).status.mode, 2);
  frame = jump(engine, 17);
  assert.deepEqual([frame.status.section, frame.status.message], [20, 17]);
  label(frame, 16, 4);
  label(frame, 17, 2);
  label(frame, 18, 3);
  assert.equal(findLabel(frame, 19, 2), undefined);
  label(frame, 40, 5);
  label(frame, 80);

  frame = jump(engine, 5);
  label(frame, 10, 5);
  label(frame, 80);
  frame = click(engine, frame, 10, 5);
  label(frame, 20);
  assert.equal(findLabel(frame, 16, 3), undefined, 'the old manual card fold is restored');
  frame = click(engine, frame, 20);
  label(frame, 16, 3);
  assert.equal(findLabel(frame, 17, 2), undefined, 'the old manual pair fold is restored');
});

test('live ACTION.jump ignores invalid and virtual handles and resolves only committed ownership', async () => {
  const engine = await createEngine(bytes, 1000, 700, true);
  const activity = exchange(20, 10, { kind: 2, ids: [16, 17, 20] });
  engine.project(snapshot([
    exchange(0, -1), exchange(10, 0), activity,
    exchange(40, 20, { kind: 3 }), exchange(50, 20, { kind: 4 }),
  ]), true);
  engine.input(ACTION.mode, 0);
  assert.equal(settle(engine).status.mode, 0);
  // Duplicate 17 rejects this candidate after scratch associates both 17 and 999 with card 10.
  assert.throws(() => engine.project(snapshot([exchange(10, -1, { ids: [17, 999, 10] }), activity])), RangeError);
  for (const handle of [undefined, -1, SECTION_CAPACITY, 17.00000001, NaN, 40, 50, 999]) {
    assert.equal(engine.input(ACTION.jump, handle), false);
    assert.equal(engine.takeLoad(), -1);
    assert.equal(engine.frame(16), null, `jump ${handle} preserves Overview and its geometry`);
  }
  const frame = jump(engine, 17);
  assert.deepEqual([frame.status.section, frame.status.message], [20, 17]);
  label(frame, 17, 2);
});

test('live ACTION.jump keeps the selected raw row still through prepend and append', async () => {
  const engine = await createEngine(bytes, 1000, 800, false);
  const partners = [[16, 17], [17, 16]];
  engine.project(snapshot([
    exchange(10, 5, { turn: 10 }), exchange(20, 10, { kind: 2, turn: 10, ids: [16, 17, 20] }),
  ], partners), true);
  const before = jump(engine, 17);
  const [x, y] = label(before, 17, 2);
  const extended = [
    exchange(5, -1, { turn: 5 }), exchange(10, 5, { turn: 5 }),
    exchange(21, 10, { kind: 2, turn: 5, ids: [15, 16, 17, 20, 21] }),
    exchange(22, 21, { turn: 5 }),
  ];
  const assertAnchored = (frame) => {
    assert.deepEqual([frame.status.section, frame.status.message], [21, 17]);
    assert.equal(frame.status.zoom, before.status.zoom);
    const [nextX, nextY] = label(frame, 17, 2);
    assert.ok(near(nextX, x) && near(nextY, y), 'the raw row stays fixed, not the old card header');
  };
  assert.equal(engine.project(snapshot(extended, partners)), 3);
  const moving = engine.frame(16);
  assert.equal(moving.more, true);
  assertAnchored(moving);
  assertAnchored(settle(engine));
  assert.equal(engine.project(snapshot([...extended, exchange(23, 22, { turn: 5 })], partners)), 1);
  assertAnchored(settle(engine));
});
