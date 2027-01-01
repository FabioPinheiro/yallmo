import assert from 'node:assert/strict';
import test from 'node:test';
import { STRIDE } from './engine.js';
import { ATLAS, createLabelAtlas, liveTitleText } from './labels.js';
import { createCanvas2D, prepareWebGPU } from './render.js';

const capacity = ATLAS.columns * ATLAS.rows;
const header = (handle) => ({
  id: `header-${handle}`, timestamp: '2026-07-07T21:16:17.456+02:00', role: 'assistant', agentId: `agent-${handle}`,
});
const instance = (id, x, r = 1) => [x, 0, 240, 22, r, 0, 0, 1, id];
const frame = (...rows) => ({ labels: new Float32Array(rows.flat()), shapes: new Float32Array(0) });

function stubGlobal(t, name, value) {
  const previous = Object.getOwnPropertyDescriptor(globalThis, name);
  Object.defineProperty(globalThis, name, { value, configurable: true });
  t.after(() => previous ? Object.defineProperty(globalThis, name, previous) : delete globalThis[name]);
}

function stubAtlasCanvas(t) {
  const canvases = [];
  const pixel = (x, y) => `${x},${y}`;
  stubGlobal(t, 'OffscreenCanvas', class {
    pixels = new Map();
    paints = 0;
    paintFonts = [];
    constructor(width, height) {
      Object.assign(this, { width, height });
      canvases.push(this);
    }
    getContext() {
      let scale = 1;
      const context = {
        scale(value) { scale = value; },
        measureText(text) {
          assert.ok(text.length <= 71, 'bound header text before measuring it');
          return { width: text.length * 6 };
        },
        clearRect: (x, y) => this.pixels.delete(pixel(x * scale, y * scale)),
        fillText: (text, x, y) => {
          this.paints++;
          this.paintFonts.push(context.font);
          this.pixels.set(pixel(x * scale, y * scale - ATLAS.height / 2), { text });
        },
        drawImage: (source, x, y, width, height, destX, destY) => {
          this.pixels.set(pixel(destX, destY), { ...source.pixels.get(pixel(x, y)) });
        },
        fillRect: (x, y) => {
          this.paints++;
          assert.equal(context.globalCompositeOperation, 'source-atop');
          this.pixels.get(pixel(x, y)).color = context.fillStyle;
        },
      };
      return context;
    }
  });
  return canvases;
}

function stubCanvas2D() {
  const drawn = new Map();
  return { drawn, getContext: () => ({
    save() {}, resetTransform() {}, restore() {}, clearRect() { drawn.clear(); },
    drawImage(source, sx, sy, width, height, x) {
      drawn.set(x, { ...source.pixels.get(`${sx},${sy}`) });
    },
  }) };
}

test('createLabelAtlas and createCanvas2D reuse visible captions and tint recycled tiles', (t) => {
  const [handle, longHandle] = [900, 920];
  const canvases = stubAtlasCanvas(t);
  const headers = [];
  headers[longHandle] = { ...header(longHandle), role: 'r'.repeat(10_000), agentId: 'a'.repeat(10_000) };
  const atlas = createLabelAtlas(headers);
  const output = stubCanvas2D();
  const renderer = createCanvas2D(output, atlas);
  const title = instance(handle * 6, 0);
  const timestamp = instance(handle * 6 + 1, 1, 0);
  const message = instance(handle * 6 + 2, 2);
  const longTitle = instance(longHandle * 6, 3);
  assert.equal(atlas.canvas.paints, 0, 'creation does not paint even loaded headers');
  renderer.draw(frame(title));
  assert.equal(output.drawn.size, 0, 'a hole in the sparse array does not draw stale text');
  headers[handle] = { ...header(handle), id: `sha256:${'0123456789abcdef'.repeat(4)}`, toolName: 'build' };
  const batch = frame(title, timestamp, message, longTitle);
  renderer.draw(batch);
  assert.deepEqual([...output.drawn.values()], [
    { text: 'assistant · build', color: 'rgb(255 0 0)' },
    { text: '2026-07-07 19:16:17 UTC', color: 'rgb(0 0 0)' },
    { text: 'assistant · 0123456789a… · build', color: 'rgb(255 0 0)' },
    { text: `${'r'.repeat(19)}… · ${'a'.repeat(11)}…`, color: 'rgb(255 0 0)' },
  ]);
  assert.equal(batch.labels[STRIDE - 1], handle * 6, 'leave WASM label IDs untouched');
  renderer.draw(frame(message, timestamp, title, longTitle));
  assert.deepEqual(canvases.map(({ paints }) => paints), [4, 4], 'a reordered viewport reuses both atlases');
  renderer.draw(frame(instance(handle * 6, 0, 0)));
  assert.deepEqual(output.drawn.get(0), { text: 'assistant · build', color: 'rgb(0 0 0)' });
  assert.deepEqual(canvases.map(({ paints }) => paints), [4, 5], 'changing tint does not repaint the glyphs');

  const pan = Array.from({ length: capacity + 1 }, (_, x) => {
    headers[x] = header(x);
    return instance(x * 6, x);
  });
  renderer.draw(frame(...pan));
  assert.equal(output.drawn.size, pan.length, 'overflow labels are not dropped');
  for (let x = 0; x < pan.length; x++) {
    assert.deepEqual(output.drawn.get(x), { text: liveTitleText(headers[x]), color: 'rgb(255 0 0)' });
  }
  assert.equal(canvases.length, 2, 'recycling does not allocate new canvases');
});

test('createLabelAtlas refreshes resident labels after edits, lazy state changes and handle reuse', (t) => {
  stubAtlasCanvas(t);
  const headers = [{ title: 'Load branches', summary: '2 unloaded branches' }];
  let loadCaption;
  const atlas = createLabelAtlas(headers, () => loadCaption);
  const output = stubCanvas2D();
  const renderer = createCanvas2D(output, atlas);
  const card = frame(instance(0, 0), instance(1, 1));
  const draw = (batch = card) => {
    renderer.draw(batch);
    return [...output.drawn.values()].map(({ text }) => text);
  };
  assert.deepEqual(draw(), ['Load branches', '2 unloaded branches']);
  loadCaption = 'Loading…';
  assert.deepEqual(draw(), ['Load branches', 'Loading…']);
  loadCaption = 'Retry';
  assert.deepEqual(draw(), ['Load branches', 'Retry']);
  loadCaption = undefined;
  delete headers[0];
  assert.deepEqual(draw(), [], 'a removed handle must not draw its resident tiles');
  headers[0] = { title: 'Session', summary: 'Session ID: one' };
  assert.deepEqual(draw(), ['Session', 'Session ID: one']);
  headers[0].title = 'New session title';
  assert.deepEqual(draw(), ['New session title', 'Session ID: one']);

  headers[0] = { ...header(0), title: 'Agent activity', summary: 'One tool pair', id: 'call', role: 'tool_call', toolName: 'build' };
  headers[1] = { ...header(1), id: 'result', role: 'tool_result', toolName: 'build' };
  headers[2] = { ...header(2), id: 'reason', role: 'reasoning' };
  assert.deepEqual(draw(frame(instance(0, 0), instance(1, 1), instance(3, 2), instance(4, 3), instance(8, 4), instance(14, 5))), [
    'Agent activity', 'One tool pair', '▶ build · 2 messages', '▼ Tool call · call · build',
    'Tool result · result · build', 'Thinking · reason · agent-2',
  ]);
  headers[0].toolName = 'a-very-long-tool-name'.repeat(10);
  assert.match(draw(frame(instance(3, 0)))[0], /^▶ a-very-long.+… · 2 messages$/);
});

test('createLabelAtlas keeps turn titles and summaries separate from normal live labels', (t) => {
  stubAtlasCanvas(t);
  const headers = [];
  headers[0] = { ...header(0), role: 'user', turnTitle: 'Exchange · header-0', turnSummary: '2 messages · 0 tools' };
  headers[24_999] = {
    ...header(24_999), role: 'user', turnTitle: `Exchange · ${'x'.repeat(80)}`, turnSummary: 's'.repeat(80),
  };
  const atlas = createLabelAtlas(headers, (handle) => handle === 0 ? 'Normal summary' : undefined);
  const output = stubCanvas2D();
  const renderer = createCanvas2D(output, atlas);
  const batch = frame(...[0, 1, 2, 5, 150_000, 149_998, 149_999, 174_999].map((id, x) => instance(id, x)));
  const draw = () => {
    renderer.draw(batch);
    return [...output.drawn.values()].map(({ text }) => text);
  };
  assert.equal(atlas.canvas.paints, 0);
  assert.deepEqual(draw(), [
    'user · agent-0', 'Normal summary', 'user · header-0 · agent-0', 'Exchange · header-0', '2 messages · 0 tools',
    '▼ user · header-24999 · agent-24999', `${headers[24_999].turnTitle.slice(0, 34)}…`, `${'s'.repeat(34)}…`,
  ]);
  const [titleFont, summaryFont, messageFont, ...fonts] = atlas.canvas.paintFonts;
  assert.notEqual(titleFont, summaryFont);
  assert.notEqual(titleFont, messageFont);
  assert.notEqual(summaryFont, messageFont);
  assert.deepEqual(fonts, [titleFont, summaryFont, messageFont, titleFont, summaryFont]);
  headers[0].turnSummary = '3 messages · 1 tool';
  assert.equal(draw()[4], '3 messages · 1 tool');
  assert.equal(atlas.canvas.paints, 9, 'only a changed caption is repainted');
  delete headers[0].turnTitle;
  delete headers[0].turnSummary;
  assert.deepEqual(draw().slice(0, 3), ['user · agent-0', 'Normal summary', 'user · header-0 · agent-0']);
  assert.equal(output.drawn.has(3), false);
  assert.equal(output.drawn.has(4), false);
});

function stubWebGPU(t, events) {
  const device = {
    queue: {
      writeBuffer() {},
      copyExternalImageToTexture(source, destination, size) {
        assert.deepEqual(source.origin, destination.origin);
        events.push(['upload', ...source.origin, ...size]);
      },
      submit([pass]) { events.push(pass); },
    },
    createShaderModule() {}, createSampler() {}, createBindGroup() {},
    async createRenderPipelineAsync({ fragment }) { return { ...fragment, getBindGroupLayout() {} }; },
    createTexture() { return { createView() {} }; },
    createBuffer({ size }) { return { size, destroy() {} }; },
    createCommandEncoder() {
      let pass, pipeline;
      return {
        beginRenderPass({ colorAttachments: [{ loadOp, storeOp }] }) {
          assert.equal(storeOp, 'store');
          pass = [loadOp];
          return {
            setIndexBuffer() {}, setVertexBuffer() {}, setBindGroup() {}, end() {},
            setPipeline(value) { pipeline = value; },
            drawIndexed(_, count) { pass.push([pipeline.entryPoint, count]); },
          };
        },
        finish() { return pass; },
      };
    },
  };
  stubGlobal(t, 'navigator', { gpu: { requestAdapter: async () => ({ requestDevice: async () => device }), getPreferredCanvasFormat() {} } });
  stubGlobal(t, 'GPUTextureUsage', { TEXTURE_BINDING: 4, COPY_DST: 2, RENDER_ATTACHMENT: 16 });
  stubGlobal(t, 'GPUBufferUsage', { COPY_DST: 8, INDEX: 16, VERTEX: 32, UNIFORM: 64 });
  return { getContext: () => ({ configure() {}, getCurrentTexture: () => ({ createView() {} }) }) };
}

test('prepareWebGPU submits all 540 logical labels before tile reuse and skips uploads for resident labels', async (t) => {
  stubAtlasCanvas(t);
  const headers = [];
  const labels = Array.from({ length: 540 }, (_, x) => {
    const handle = 1000 + x * 2;
    headers[handle] = header(handle);
    return instance(handle * 6, x);
  });
  const events = [];
  const gpuCanvas = stubWebGPU(t, events);
  const atlas = createLabelAtlas(headers);
  const renderer = (await prepareWebGPU(atlas)).attach(gpuCanvas);
  const shapes = new Float32Array(STRIDE);
  renderer.draw({ ...frame(), shapes });
  assert.deepEqual(events.splice(0), [['clear', ['shape', 1]]]);
  renderer.draw({ ...frame(...labels), shapes });
  assert.deepEqual(events.splice(0).map(([op, ...details]) => op === 'upload' ? [op] : [op, ...details]), [
    ['upload'], ['clear', ['shape', 1], ['text', capacity]],
    ['upload'], ['load', ['text', capacity]],
    ['upload'], ['load', ['text', labels.length - capacity * 2]],
  ]);
  assert.equal(atlas.canvas.paints, labels.length);
  renderer.draw(frame(...labels.slice(-10).reverse()));
  assert.deepEqual(events.splice(0), [['clear', ['text', 10]]]);
  assert.equal(atlas.canvas.paints, labels.length);

  renderer.draw(frame(labels[0], labels.at(-1)));
  const [upload, pass] = events.splice(0);
  assert.equal(upload[0], 'upload');
  assert.deepEqual(upload.slice(3), [ATLAS.width, ATLAS.height]);
  assert.deepEqual(pass, ['clear', ['text', 2]]);
  assert.equal(atlas.canvas.paints, labels.length + 1);
});
