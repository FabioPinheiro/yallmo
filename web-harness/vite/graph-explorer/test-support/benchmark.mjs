import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { arch, cpus, platform, release } from 'node:os';
import { ACTION, createEngine, STRIDE } from '../engine.js';
import { createSyntheticHistory } from './synthetic-history.js';

const runs = Number(process.argv[2] ?? 3);
if (!Number.isSafeInteger(runs) || runs < 1) throw new RangeError('Usage: node benchmark.mjs [positive trial count]');
const bytes = await readFile(new URL('../engine.wasm', import.meta.url));
const width = 1280;
const height = 840;
const frameMs = 16;
const now = () => performance.now();
const percentile = (values, p) => values.toSorted((a, b) => a - b)[Math.ceil(p * values.length) - 1];
const round = (n) => Number(n.toFixed(4));
const measure = (work) => {
  const start = now();
  const result = work();
  return [result, now() - start];
};

// Move up/back near the newest tip and across the adjacent lanes; both paths
// return to the same viewport. Same trace at every size, at the reset zoom.
function pan(engine, frames, samples) {
  let x = 0;
  let y = 0;
  for (let i = 1; i <= frames; i++) {
    const nextX = (60 - Math.abs(i % 120 - 60)) * (i % 240 < 120 ? 5 : -5);
    const nextY = (120 - Math.abs(i % 240 - 120)) * 36;
    const [frame, elapsed] = measure(() => {
      engine.input(ACTION.pan, nextX - x, nextY - y);
      return engine.frame(frameMs);
    });
    assert.ok(frame && !frame.more, 'settled pan must present once');
    if (samples) samples.push([elapsed, frame.shapes.length / STRIDE, frame.labels.length / STRIDE,
      frame.shapes.byteLength + frame.labels.byteLength]);
    x = nextX;
    y = nextY;
  }
  assert.equal(engine.frame(frameMs), null, 'settled engine must idle without input');
}

console.log(JSON.stringify({
  node: process.version, os: `${platform()} ${release()}`, arch: arch(), cpu: cpus()[0]?.model,
  width, height, trials: runs, warmupFramesPerTrial: 240, sampledFramesPerTrial: 720,
  wasmModuleBytes: bytes.length,
}));

for (const messages of [1_000, 10_000, 100_000]) {
  const pages = createSyntheticHistory(messages);
  const sections = messages / 4;
  const trials = [];
  const samples = [];
  for (let run = 0; run < runs; run++) {
    const start = now();
    const engine = await createEngine(bytes, width, height, false, []);
    const setupMs = now() - start;
    const [firstAdded, firstPageMs] = measure(() => engine.restart(pages[0]));
    assert.equal(firstAdded, pages[0].length);
    const [first, firstBatchMs] = measure(() => engine.frame(frameMs));
    assert.ok(first.shapes.length && !first.more);
    const firstShapes = first.shapes.length / STRIDE;
    const firstLabels = first.labels.length / STRIDE;
    const firstMemory = engine.memoryBytes;
    const [rest, remainingPagesMs] = measure(() => {
      let admitted = 0;
      for (let i = 1; i < pages.length; i++) admitted += engine.applyDelta(pages[i]);
      return admitted;
    });
    assert.equal(firstAdded + rest, sections);
    const [settleFrames, settleMs] = measure(() => {
      for (let i = 1; i <= 200; i++) {
        const frame = engine.frame(frameMs);
        assert.ok(frame);
        if (!frame.more) return i;
      }
      assert.fail('Blood did not settle');
    });
    const settledMemory = engine.memoryBytes;
    engine.input(ACTION.reset);
    assert.equal(engine.frame(frameMs).more, false);
    pan(engine, 240);
    pan(engine, 720, samples);
    trials.push({ setupMs, firstPageMs, firstBatchMs, firstVisibleMs: firstPageMs + firstBatchMs,
      ingestMs: firstPageMs + remainingPagesMs, settleMs, settleFrames, firstShapes, firstLabels,
      firstMemory, settledMemory, peakMemory: engine.memoryBytes });
  }
  const med = (key) => round(percentile(trials.map((trial) => trial[key]), 0.5));
  const panMetrics = (column) => {
    const values = samples.map((sample) => sample[column]);
    return { p50: round(percentile(values, 0.5)), p95: round(percentile(values, 0.95)), max: round(values.reduce((a, b) => Math.max(a, b))) };
  };
  console.log(JSON.stringify({
    messages, residentSections: sections, pages: pages.length,
    ms: { setup: med('setupMs'), firstPage: med('firstPageMs'), firstBatch: med('firstBatchMs'),
      firstVisible: med('firstVisibleMs'), ingestAllPages: med('ingestMs'), settleAfterIngest: med('settleMs'), pan: panMetrics(0) },
    settleFrames: med('settleFrames'),
    firstBatchInstances: { shapes: med('firstShapes'), labels: med('firstLabels') },
    panInstances: { shapes: panMetrics(1), labels: panMetrics(2) }, panBatchBytes: panMetrics(3),
    wasmMemoryBytes: { first: med('firstMemory'), settled: med('settledMemory'), peak: trials.reduce((max, trial) => Math.max(max, trial.peakMemory), 0) },
  }));
}
