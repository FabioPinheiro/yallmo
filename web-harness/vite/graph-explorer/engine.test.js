import { readFile } from 'node:fs/promises';
import assert from 'node:assert/strict';
import test from 'node:test';
import { ACTION, createEngine, DELTA_CAPACITY, INITIAL_LABEL_CAPACITY, INITIAL_SHAPE_CAPACITY, SECTION_CAPACITY, STRIDE } from './engine.js';
import { createLongHistoryPages, FULL_LISBON, LISBON_PAGES } from './test-support/fixtures.js';
import { createSyntheticHistory } from './test-support/synthetic-history.js';

const bytes = await readFile(new URL('./engine.wasm', import.meta.url));
const setup = (reduce = true, width = 1220, height = 510, records = FULL_LISBON) => createEngine(bytes, width, height, reduce, records);

function quads(plane) {
  const result = [];
  for (let i = 0; i < plane.length; i += STRIDE) result.push(Array.from(plane.subarray(i, i + STRIDE)));
  return result;
}

const label = (batch, section, slot = 0) => quads(batch.labels).find((quad) => quad[8] === section * 6 + slot);
const card = (batch, section) => {
  const [x, y] = label(batch, section);
  return [x + 10, y + 6];
};

function settle(engine) {
  for (let i = 0; i < 160; i++) {
    const batch = engine.frame(16);
    if (!batch?.more) return batch;
  }
  assert.fail('Blood did not converge');
}

test('Blood Wasm has no imports and produces culled instanced shapes and typed atlas labels only while dirty', async () => {
  assert.deepEqual(WebAssembly.Module.imports(await WebAssembly.compile(bytes)), []);
  const engine = await setup();
  const frame = settle(engine);
  assert.ok(frame.shapes.length > frame.labels.length);
  assert.deepEqual(frame.status, { zoom: frame.status.zoom, mode: 1, expanded: 1, section: -1, message: -1 });
  assert.ok(frame.status.zoom > 0.6 && frame.status.zoom < 1);
  // Initial 1280×720 harness-sized viewport fits the shared root and all three tips.
  for (const section of [0, 4, 7, 10]) {
    const [x, y, w, h] = label(frame, section);
    assert.ok(x >= 0 && x + w < 1220 && y >= 0 && y + h < 510);
  }
  assert.ok(label(frame, 4, 5));
  assert.ok(!label(frame, 3, 2));
  assertAtlas(frame, FULL_LISBON.length);
  assert.equal(engine.frame(16), null);
  engine.input(ACTION.pan, 3000, 0);
  const offscreen = settle(engine);
  assert.equal(offscreen.shapes.length, 0);
  assert.equal(offscreen.labels.length, 0);
  assert.equal(engine.frame(16), null);
});

test('Hybrid toggles independently, global modes ignore overrides and Hybrid restores them', async () => {
  const engine = await setup();
  let frame = settle(engine);
  for (const id of [1, 2]) {
    engine.input(ACTION.activate, ...card(frame, id));
    frame = settle(engine);
    assert.equal(frame.status.section, id);
  }
  assert.equal(frame.status.expanded, 3);
  assert.ok(label(frame, 1, 2) && label(frame, 2, 2));
  engine.input(ACTION.activate, ...card(frame, 1));
  frame = settle(engine);
  assert.equal(frame.status.expanded, 2);
  assert.ok(!label(frame, 1, 2) && label(frame, 2, 2));
  for (const [mode, expanded] of [[0, 0], [2, 11], [1, 2]]) {
    engine.input(ACTION.mode, mode);
    frame = settle(engine);
    assert.equal(frame.status.mode, mode);
    assert.equal(frame.status.expanded, expanded);
  }
  assert.ok(!label(frame, 1, 2) && label(frame, 2, 2));
});

test('Hybrid zoom opens only the pointer-nearest section, with hysteresis and manual choices', async () => {
  const engine = await setup(true, 1280, 840);
  let frame = settle(engine);
  engine.input(ACTION.activate, ...card(frame, 0));
  frame = settle(engine);
  assert.equal(frame.status.expanded, 2);
  const point = card(frame, 2);
  const zoom = frame.status.zoom;
  engine.input(ACTION.zoom, ...point, 1.7 / zoom);
  frame = settle(engine);
  assert.equal(frame.status.expanded, 3);
  assert.ok(label(frame, 2, 2));
  assert.ok(!label(frame, 3, 2));
  engine.input(ACTION.zoom, ...point, 1.4 / 1.7);
  frame = settle(engine);
  assert.equal(frame.status.expanded, 3);
  engine.input(ACTION.zoom, ...point, 1.1 / 1.4);
  frame = settle(engine);
  assert.equal(frame.status.expanded, 2);
  assert.ok(label(frame, 0, 2));
  assert.ok(!label(frame, 2, 2));
});

test('Convergence keeps the focused card anchored while older ranks grow and supports keyboard focus', async () => {
  const engine = await setup(false);
  let frame = settle(engine);
  const before = card(frame, 4);
  engine.input(ACTION.mode, 2);
  let frames = 0;
  do {
    frame = engine.frame(16);
    assert.ok(frame);
    const after = card(frame, 4);
    assert.ok(Math.hypot(after[0] - before[0], after[1] - before[1]) < 0.01);
    assert.ok(++frames < 160, 'Blood did not converge');
  } while (frame.more);
  assert.ok(frames > 1);
  assert.equal(engine.frame(16), null);
  engine.input(ACTION.focus, 1);
  frame = settle(engine);
  assert.equal(frame.status.section, 0);
  assert.ok(label(frame, 0));
  engine.input(ACTION.toggle);
  frame = settle(engine);
  assert.equal(frame.status.mode, 1);
  assert.equal(frame.status.expanded, 1);
  engine.input(ACTION.reset);
  frame = settle(engine);
  const [x, y] = label(frame, 4, 2);
  engine.input(ACTION.activate, x + 10, y + 8);
  frame = settle(engine);
  assert.equal(frame.status.section, 4);
  assert.equal(frame.status.message, 0);
});

const record = (handle, parent, recency = 0, labelGroup = 11) => ({
  handle, parent, messages: 3, tip: false, recency, labelGroup,
});
const stubs = (batch) => quads(batch.shapes).filter((quad) => quad[7] === Math.fround(0.82));
const linkAlphas = [0.40, 0.65].map(Math.fround);
const links = (batch) => quads(batch.shapes).filter((quad) => linkAlphas.includes(quad[7]));

function near(point, expected, tolerance = 0.01) {
  assert.ok(Math.hypot(point[0] - expected[0], point[1] - expected[1]) <= tolerance,
    `${point} is not within ${tolerance} CSS px of ${expected}`);
}

function assertAtlas(batch, groupCount = 14) {
  assert.equal(batch.shapes.length % STRIDE, 0);
  assert.equal(batch.labels.length % STRIDE, 0);
  for (const quad of quads(batch.labels)) {
    assert.ok(quad.every(Number.isFinite));
    const id = quad[8];
    assert.ok(Number.isInteger(id) && id >= 0 && id < groupCount * 6, `label ${id} is outside the fixture groups`);
  }
}

test('newest-first Lisbon replay is idempotent and settles to the same topology in either arrival order', async () => {
  const newest = await setup(true, 1220, 510, LISBON_PAGES[0]);
  const first = settle(newest);
  assert.deepEqual(quads(first.labels).filter((quad) => quad[8] % 6 === 0).map((quad) => quad[8] / 6), [4, 7, 10]);
  assert.equal(stubs(first).length, 9);
  assert.equal(links(first).length, 0);
  assert.equal(newest.applyDelta(LISBON_PAGES[0]), 0);
  assert.equal(newest.frame(16), null);
  for (const page of LISBON_PAGES.slice(1)) assert.equal(newest.applyDelta(page), page.length);
  assert.equal(newest.applyDelta(FULL_LISBON), 0);
  assert.equal(stubs(settle(newest)).length, 0);

  const oldest = await setup(true, 1220, 510, []);
  for (const page of LISBON_PAGES.toReversed()) oldest.applyDelta(page.toReversed());
  const baseline = settle(await setup());
  for (const engine of [newest, oldest]) {
    // Reset canonicalizes just the viewport and local choices, not topology.
    engine.input(ACTION.reset);
    assert.deepEqual(settle(engine), baseline);
  }
});

test('short partial Lisbon leaves room above the newest card for the late shared fork', async () => {
  const height = 620;
  const engine = await setup(false, 1000, height, LISBON_PAGES[0]);
  let frame = settle(engine);
  const header = card(frame, 4);
  const zoom = frame.status.zoom;
  const top = label(frame, 4)[1] - 6 * zoom;
  assert.ok(top > height / 2);
  assert.ok(top + (56 + 4 * 33 + 8) * zoom <= height - 22);
  for (const page of LISBON_PAGES.slice(1)) {
    engine.applyDelta(page);
    frame = settle(engine);
    near(card(frame, 4), header, 2);
  }
  assert.ok(label(frame, 1)[1] > 0);
  assert.ok(label(frame, 1)[1] < label(frame, 2)[1]);
});

test('Blood draws roots without stubs, and shared missing parents do not create a fork until admitted', async () => {
  // The actual parent has older recency than its own parent and both children.
  const root = record(0, -1, 3, 0);
  const children = [record(2, 1, 1, 2), record(5, 1, 1, 5)];
  const engine = await setup(true, 1280, 840, [root, ...children]);
  let frame = settle(engine);
  const markers = stubs(frame);
  assert.equal(markers.length, 6);
  assert.equal(links(frame).length, 0);
  for (const { handle } of [root, ...children]) {
    const [x, y] = label(frame, handle);
    const z = frame.status.zoom;
    const aligned = markers.filter(([left, top, width]) =>
      Math.abs(left + width / 2 - (x + 112 * z)) < 0.01 && top < y);
    assert.equal(aligned.length, handle ? 3 : 0);
  }
  assert.equal(engine.applyDelta([record(1, 0, 0, 1)]), 1);
  engine.input(ACTION.pan, 0, -180);
  frame = settle(engine);
  assert.equal(stubs(frame).length, 0);
  assert.ok(label(frame, 0)[1] < label(frame, 1)[1]);
  assert.ok(label(frame, 1)[1] < label(frame, 2)[1]);
  near([label(frame, 2)[0], label(frame, 2)[1]], [label(frame, 1)[0], label(frame, 5)[1]]);
  assert.ok(label(frame, 5)[0] < label(frame, 2)[0]);
  assert.equal(links(frame).filter((quad) => quad[2] > 200 && quad[3] < 3).length, 1, 'one actual branch elbow');
});

test('Wasm rejects malformed or oversized buffers, and delta/restart validation is atomic', async () => {
  const { instance: { exports: wasm } } = await WebAssembly.instantiate(bytes);
  wasm.__wasm_call_ctors();
  const scene = wasm.blood_alloc(wasm.scene_bytes(), 16);
  const scratch = wasm.blood_alloc(6 * 4, 16);
  wasm.init(scene, 1220, 510, 1);
  assert.equal(wasm.apply_delta(scene, scratch, 5, 0), -1);
  assert.equal(wasm.apply_delta(scene, scratch, (DELTA_CAPACITY + 1) * 6, 0), -1);
  const packed = new Int32Array(wasm.memory.buffer, scratch, 6);
  packed.set([SECTION_CAPACITY - 1, -1, 4, 2, 0, 11]);
  assert.equal(wasm.apply_delta(scene, scratch, 6, 0), -2, 'reject non-boolean flag in Wasm');
  packed[3] = 1;
  assert.equal(wasm.apply_delta(scene, scratch, 6, 0), 1, 'last handle is valid');
  assert.equal(wasm.apply_delta(scene, scratch, 6, 0), 0, 'raw replay');

  const child = record(2, 1);
  const engine = await setup(true, 1220, 510, [child]);
  settle(engine);
  const parent = record(1, -1);
  assert.throws(() => engine.applyDelta(Array(DELTA_CAPACITY + 1).fill(parent)), /invalid delta size/);
  for (const invalid of [
    { handle: SECTION_CAPACITY }, { parent: SECTION_CAPACITY }, { parent: -2 }, { messages: 5 },
    { messages: 0 }, { labelGroup: SECTION_CAPACITY }, { recency: -1 }, { recency: 1.5 },
  ]) {
    assert.throws(() => engine.applyDelta([{ ...parent, ...invalid }]), /invalid section record/);
  }
  assert.throws(() => engine.applyDelta([null]), /invalid section record/);
  assert.throws(() => engine.applyDelta([parent, { ...child, parent: 0 }]), /conflicting section record/);
  assert.throws(() => engine.applyDelta([parent, { ...parent, recency: 4 }]), /conflicting section record/);
  assert.throws(() => engine.applyDelta([record(1, 2)]), /parent cycle/);
  assert.throws(() => engine.restart([record(4, 4)]), /parent cycle/);
  assert.equal(engine.frame(16), null, 'failed changes leave the prior scene idle');
  assert.equal(engine.applyDelta([child]), 0, 'failed restart did not discard existing records');
  assert.equal(engine.applyDelta([parent, parent]), 1, 'failed admission did not add the first record');
  assert.equal(stubs(settle(engine)).length, 0);
  assert.equal(engine.restart([]), 0);
  const empty = settle(engine);
  assert.equal(empty.shapes.length, 0);
  assert.equal(empty.labels.length, 0);
  assert.equal(empty.status.expanded, 0);
  assert.equal(engine.frame(16), null);
  assert.equal(engine.restart(FULL_LISBON), FULL_LISBON.length);
  assert.ok(label(settle(engine), 4, 5));
});

test('late pages preserve a selected header and row through convergence, including a newer pan and zoom', async () => {
  const engine = await setup(false, 1600, 940, LISBON_PAGES[0]);
  let frame = settle(engine);
  const header = card(frame, 7);
  engine.input(ACTION.activate, ...header); // manual expand; also focus the header
  frame = settle(engine);
  assert.equal(frame.status.section, 7);
  assert.equal(frame.status.expanded, 2);
  // Insert the detached-for-now true root out of order to force a lane change
  // as well as a shift in rank once the other parents are admitted.
  const root = FULL_LISBON.find(({ handle }) => handle === 0);
  engine.applyDelta([root, ...LISBON_PAGES[1]]);
  let headerFrames = 0;
  do {
    frame = engine.frame(16);
    assert.ok(frame && ++headerFrames < 160);
    assert.equal(frame.status.section, 7);
    near(card(frame, 7), header, 2);
  } while (frame.more);
  assert.ok(headerFrames > 1);

  const row = label(frame, 7, 3).slice(0, 2);
  engine.input(ACTION.activate, row[0] + 10, row[1] + 8);
  frame = settle(engine);
  assert.equal(frame.status.message, 1);
  engine.applyDelta(LISBON_PAGES[2]);
  frame = engine.frame(16);
  assert.ok(frame.more);
  near(label(frame, 7, 3), row, 2);
  const pan = [33, -24];
  engine.input(ACTION.pan, ...pan);
  const cursor = [800, 450];
  const zoom = 1.5;
  engine.input(ACTION.zoom, ...cursor, zoom);
  const expected = row.map((position, axis) => cursor[axis] + (position + pan[axis] - cursor[axis]) * zoom);
  const previousZoom = frame.status.zoom;
  engine.applyDelta(LISBON_PAGES[3]); // root is replayed, handle 1 joins its forks
  let frames = 0;
  do {
    frame = engine.frame(16);
    assert.ok(frame && ++frames < 160);
    assert.equal(frame.status.section, 7);
    assert.equal(frame.status.message, 1);
    assert.ok(Math.abs(frame.status.zoom - previousZoom * zoom) < 0.00001);
    near(label(frame, 7, 3), expected, 2);
  } while (frame.more);
  assert.ok(frames > 1);
  assert.equal(engine.frame(16), null);
  engine.input(ACTION.mode, 0);
  frame = settle(engine);
  assert.ok(!label(frame, 7, 3));
  engine.input(ACTION.mode, 1);
  frame = settle(engine);
  assert.ok(label(frame, 7, 3), 'manual override still applies to the same stable section');
});

test('large synthetic history admits 1,024 messages in bounded pages and renders culled batches', async () => {
  const pages = createLongHistoryPages();
  const records = pages.flat();
  assert.equal(records.reduce((count, item) => count + item.messages, 0), 1024);
  assert.ok(records.every((item, index) => !index || item.recency < records[index - 1].recency));
  const engine = await setup(false, 1280, 840, LISBON_PAGES[0]);
  settle(engine);
  assert.equal(engine.restart(pages[0]), pages[0].length);
  let frame = settle(engine);
  assert.ok(frame.labels.length > 0);
  assertAtlas(frame);
  for (const page of pages.slice(1)) {
    assert.ok(page.length <= DELTA_CAPACITY);
    assert.equal(engine.applyDelta(page), page.length);
    frame = settle(engine);
    assertAtlas(frame);
    assert.equal(engine.frame(16), null);
  }
  engine.input(ACTION.mode, 2);
  frame = settle(engine);
  assert.equal(frame.status.expanded, records.length);
  assert.ok(frame.labels.length > 0 && frame.labels.length < records.length * STRIDE);
  const visited = new Set();
  for (let i = 0; i < records.length; i++) {
    engine.input(ACTION.focus, 1);
    frame = settle(engine);
    assert.ok(frame.labels.length > 0);
    assert.ok(!visited.has(frame.status.section), `revisited ${frame.status.section} before wrap`);
    visited.add(frame.status.section);
  }
  assert.deepEqual(visited, new Set(records.map(({ handle }) => handle)));
  assert.equal(engine.frame(16), null);
});

test('synthetic newest-first branching history keeps all 100,000 messages in 25,000 Blood sections', async () => {
  const pages = createSyntheticHistory(100_000);
  const records = pages.flat();
  assert.equal(pages.length, Math.ceil(SECTION_CAPACITY / DELTA_CAPACITY));
  assert.equal(records.length, SECTION_CAPACITY);
  assert.equal(records.reduce((messages, section) => messages + section.messages, 0), 100_000);
  assert.ok(records.every(({ handle, parent, recency }, i) => handle === i &&
    (parent === -1 || parent > handle && records[parent].recency < recency) &&
    (i === 0 || recency < records[i - 1].recency)));
  assert.equal(records[11].parent, records[14].parent, 'trunk and branch meet at a late parent');
  const engine = await setup(false, 1280, 840, pages[0]);
  engine.input(ACTION.focus, 1);
  assert.ok(stubs(settle(engine)).length > 0);
  engine.input(ACTION.reset);
  settle(engine);
  for (const page of pages.slice(1)) assert.equal(engine.applyDelta(page), page.length);
  assert.equal(stubs(settle(engine)).length, 0);
  assert.equal(engine.applyDelta(pages.at(-1)), 0);
  assert.equal(engine.frame(16), null);
  engine.input(ACTION.reset);
  settle(engine);
  engine.input(ACTION.mode, 2);
  assert.equal(settle(engine).status.expanded, SECTION_CAPACITY);
  for (let i = 0; i < 32; i++) {
    engine.input(ACTION.pan, i % 2 ? -7 : 7, 42);
    const frame = engine.frame(16);
    assert.equal(frame.more, false);
    assert.ok(frame.shapes.length > 0 && frame.shapes.length < 500 * STRIDE);
    assertAtlas(frame);
    assert.equal(engine.frame(16), null);
  }
  assert.equal(engine.restart(pages[0]), pages[0].length);
  assert.equal(settle(engine).status.expanded, 1);
  assert.equal(engine.applyDelta(pages.at(-1)), pages.at(-1).length, 'restart cleared even the oldest handles');
});

test('settled spatial culling includes a fork elbow with both endpoint cards outside the viewport', async () => {
  const width = 28000;
  const height = 460;
  const root = record(0, -1, 1000, 0);
  const branch = record(2, 0, 0, 2);
  const other = Array.from({ length: 28 }, (_, i) => record(i + 3, -1));
  const engine = await setup(true, width, height, [root, record(1, 0, 0, 1), branch, ...other]);
  const wide = settle(engine);
  const elbow = links(wide).find((quad) => quad[2] > 1000 && quad[3] < 3);
  assert.ok(elbow);
  // New camera center is at the midpoint of the elbow but far from either card.
  const elbowX = elbow[0] + elbow[2] / 2;
  const elbowY = elbow[1] + elbow[3] / 2;
  const yShift = height / 2 - elbowY;
  engine.input(ACTION.resize, 120, 12);
  engine.input(ACTION.pan, width / 2 - elbowX, yShift);
  const crossing = settle(engine);
  assert.equal(crossing.labels.length, 0);
  const [line] = quads(crossing.shapes);
  assert.equal(crossing.shapes.length, STRIDE);
  assert.ok(line[0] < 0 && line[0] + line[2] > 120 && line[1] > 0);
  engine.input(ACTION.pan, 0, 13);
  const outside = settle(engine);
  assert.equal(outside.shapes.length, 0);
  assert.equal(outside.labels.length, 0);
});

test('settled culling includes stubs and card shadow at viewport boundaries', async () => {
  const records = [record(0, 32, 100, 0), ...Array.from({ length: 31 }, (_, i) => record(i + 1, -1))];
  const engine = await setup(true, 1200, 460, records);
  const batch = settle(engine);
  const [lx, ly] = label(batch, 0);
  const zoom = batch.status.zoom;
  const x = lx + 112 * zoom;
  const top = ly - 6 * zoom;
  engine.input(ACTION.resize, 60, 8);
  engine.input(ACTION.pan, 600 - x, 230 - (top - 19 * zoom));
  const stubOnly = settle(engine);
  assert.equal(stubOnly.labels.length, 0);
  assert.equal(quads(stubOnly.shapes).length, stubs(stubOnly).length);
  assert.ok(stubs(stubOnly).length > 0);
  engine.input(ACTION.pan, 0, -(19 + 56 + 3 * 33 + 8 + 4) * zoom);
  const shadowOnly = settle(engine);
  assert.equal(shadowOnly.labels.length, 0);
  assert.equal(quads(shadowOnly.shapes).length, 1, 'shadow survives when the card itself is offscreen');
});

test('oversized visible batches grow both Wasm planes without truncation, including during easing', async () => {
  const records = Array.from({ length: 32 }, (_, handle) => ({
    ...record(handle, -1, 32 - handle, handle), messages: 4,
  }));
  const engine = await setup(false, 1280, 540, records);
  const narrow = settle(engine);
  assert.ok(narrow.shapes.length / STRIDE < INITIAL_SHAPE_CAPACITY && narrow.labels.length / STRIDE < INITIAL_LABEL_CAPACITY);
  engine.input(ACTION.resize, 14000, 540);
  engine.input(ACTION.mode, 2);
  let frame = engine.frame(16);
  assert.equal(frame.more, true);
  assert.equal(frame.shapes.length / STRIDE, 31 * 6 + 14);
  assert.equal(frame.labels.length / STRIDE, 32 * 2 + 4, 'overflow retry did not generate any extra eased rows');
  assert.ok(frame.shapes.length / STRIDE > INITIAL_SHAPE_CAPACITY && frame.labels.length / STRIDE > INITIAL_LABEL_CAPACITY);
  frame = settle(engine);
  assert.equal(frame.shapes.length / STRIDE, 32 * 14);
  assert.equal(frame.labels.length / STRIDE, 32 * 6);
  assert.deepEqual(quads(frame.labels).filter((quad) => quad[8] % 6 === 0).map((quad) => quad[8] / 6),
    records.map(({ labelGroup }) => labelGroup), 'paint order remains ascending by handle, not lane');
  assert.equal(engine.frame(16), null);
});

test('full-depth keyboard order, late parent and layout easing converge without large-coordinate anchor drift', async () => {
  const newest = 0;
  const oldest = SECTION_CAPACITY - 1;
  const history = Array.from({ length: SECTION_CAPACITY }, (_, handle) => ({
    ...record(handle, handle === oldest ? -1 : handle + 1, SECTION_CAPACITY - handle, handle ? 11 : 4), messages: 4,
  }));
  const engine = await setup(false, 1280, 840, history.slice(0, DELTA_CAPACITY));
  for (let i = DELTA_CAPACITY; i < oldest; i += DELTA_CAPACITY) {
    assert.equal(engine.applyDelta(history.slice(i, Math.min(i + DELTA_CAPACITY, oldest))), Math.min(DELTA_CAPACITY, oldest - i));
  }
  settle(engine);
  engine.input(ACTION.reset);
  settle(engine);
  engine.input(ACTION.focus, -1);
  assert.equal(settle(engine).status.section, newest);
  engine.input(ACTION.focus, 1);
  assert.equal(settle(engine).status.section, oldest - 1);
  engine.input(ACTION.focus, -1);
  let frame = settle(engine);
  assert.equal(frame.status.section, newest);
  const before = card(frame, 4);
  function settleAnchored(expected) {
    for (let i = 0; i < 160; i++) {
      const frame = engine.frame(16);
      assert.equal(frame.status.section, newest);
      near(card(frame, 4), expected, 2);
      if (!frame.more) return frame;
    }
    assert.fail('large-coordinate easing did not converge');
  }
  engine.input(ACTION.mode, 2);
  frame = settleAnchored(before);
  assert.equal(frame.status.expanded, oldest);
  assert.equal(engine.applyDelta([history[oldest]]), 1);
  assert.ok(engine.frame(16).more);
  const [dx, dy] = [22.25, -31.125];
  engine.input(ACTION.pan, dx, dy);
  frame = settleAnchored([before[0] + dx, before[1] + dy]);
  assert.equal(frame.status.expanded, SECTION_CAPACITY);
  assert.equal(engine.frame(16), null);
});

test('ACTION.fit brings more than 32 records into view and allows zooming in and back out', async () => {
  assert.equal(ACTION.fit, 9);
  const width = 1280;
  const height = 840;
  const records = Array.from({ length: 40 }, (_, handle) => record(handle, handle - 1, handle, handle));
  const engine = await setup(true, width, height, records.slice(0, 32));
  settle(engine);
  assert.equal(engine.applyDelta(records.slice(32)), 8);
  const initialZoom = settle(engine).status.zoom;
  engine.input(ACTION.fit);
  const fitted = settle(engine);
  const fitZoom = fitted.status.zoom;
  assert.ok(fitZoom < Math.min(initialZoom, 0.32));
  // Labels are hidden below 0.42 zoom; the main rectangle is 284 world units wide.
  const cardWidth = Math.fround(284 * fitZoom);
  const cards = quads(fitted.shapes).filter(([, , w]) => w === cardWidth);
  assert.equal(cards.length, records.length);
  for (const [x, y, w, h] of cards) {
    assert.ok(x >= 0 && y >= 0 && x + w <= width && y + h <= height);
  }
  engine.input(ACTION.zoom, -1, -1, 1.5);
  assert.ok(settle(engine).status.zoom > fitZoom);
  engine.input(ACTION.zoom, -1, -1, 0.5);
  assert.equal(settle(engine).status.zoom, fitZoom);
});

test('zoom detail can find the nearest section after panning more than a million world units away', async () => {
  const engine = await setup(true, 1280, 840, [record(0, -1, 2, 0), record(1, -1, 1, 1)]);
  const before = settle(engine);
  engine.input(ACTION.pan, 2_000_000, 0);
  engine.input(ACTION.zoom, -1, -1, 1.8 / before.status.zoom);
  const frame = settle(engine);
  assert.equal(frame.status.expanded, 2, 'the closer, left-hand card opens even though neither card is on screen');
  assert.equal(frame.shapes.length, 0);
});
