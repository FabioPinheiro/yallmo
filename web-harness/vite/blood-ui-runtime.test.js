import { strict as assert } from 'node:assert';
import { createServer } from 'node:http';
import { mkdtemp, readdir, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, expect } from '@playwright/test';
import { build } from 'vite';
import { HEADER, FLAG_QUIT } from './blood-ui/upstream/abi.js';
import { boundedSurfaceModule, MAX_WASM_BYTES, SURFACE_PLANES } from './blood-ui/wasm-contract.js';

const leb = n => n < 128 ? [n] : [(n & 127) | 128, ...leb(n >>> 7)];
const vector = values => [...leb(values.length), ...values.flat()];
const section = (id, payload) => [id, ...vector(payload)];
const name = text => vector([...Buffer.from(text)]);
const i32 = 0x7f, i64 = 0x7e, f32 = 0x7d;
const zero = [0x41, 0x00];
const loop = [0x03, 0x40, 0x0c, 0, 0x0b, 0x00];
const storeAtHeader = (offset, ...value) => [0x20, 6, 0x41, ...value, 0x36, 2, offset];

// A minimal test surface with Blood's ABI, not a second renderer. Allows precise failure
// cases without relying on or modifying the compiler that produces the real switches app.
function testModule({ memory = [0, 1], imports = false, start = false, wrongSignature = false, mode } = {}) {
  const step = mode === 'trap' ? [0x00]
    : [...storeAtHeader(0, mode === 'version' ? 3 : 2),
      ...(['tris', 'icons', 'images', 'glyphs'].includes(mode) ? storeAtHeader(HEADER[mode], 1) : []),
      ...(mode === 'quit' ? storeAtHeader(HEADER.flags, FLAG_QUIT) : []),
      ...(mode === 'large-frame' ? storeAtHeader(8, 0x81, 0x08) : []),
      ...(mode === 'step-loop' ? [0x20, 2, 0x41, 7, 0x46, 0x04, 0x40, ...loop, 0x0b] : []),
      0x41, 1];
  const functions = [
    ['open_surface', [f32, f32, i32], [i64], mode === 'open-loop' ? loop : [0x42, 1]],
    ['step_surface', [i64, i64, ...Array(6).fill(i32)], [i32], step],
    ['close_surface', [i64], [i32], zero],
    ['edit_surface', [...Array(4).fill(i64), ...Array(5).fill(i32)], [i32], zero],
    ['blood_alloc', wrongSignature ? [i32] : [i32, i32], [i32], [0x41, 0x80, 2]],
    ['blood_free', [i32, i32], [], []],
    ['__wasm_call_ctors', [], [], []],
    ...SURFACE_PLANES.map(plane => [`read_surface_${plane}`, [i64, i32, i32], [i32], zero]),
  ];
  return Uint8Array.from([
    0, 97, 115, 109, 1, 0, 0, 0,
    ...section(1, vector(functions.map(([, params, returns]) => [0x60, ...vector(params), ...vector(returns)]))),
    ...(imports ? section(2, vector([[...name('network'), ...name('send'), 0, 6]])) : []),
    ...section(3, vector(functions.map((_, n) => leb(n)))),
    ...section(5, vector([memory])),
    ...section(7, vector([[...name('memory'), 2, 0], ...functions.map(([key], n) => [...name(key), 0, ...leb(n)])])),
    ...(start ? section(8, [6]) : []),
    ...section(10, vector(functions.map(([, , , body]) => vector([0, ...body, 0x0b])))),
  ]);
}

test('Blood UI validates its Wasm contract and caps otherwise unbounded memory', () => {
  const bytes = testModule();
  const instance = new WebAssembly.Instance(new WebAssembly.Module(boundedSurfaceModule(bytes)));
  assert.equal(instance.exports.memory.buffer.byteLength, 64 * 1024);
  assert.throws(() => instance.exports.memory.grow(1024), RangeError);
  assert.throws(() => boundedSurfaceModule(testModule({ memory: [0, ...leb(1025)] })), /memory exceeds/);
  assert.throws(() => boundedSurfaceModule(testModule({ memory: [1, 1, ...leb(1025)] })), /memory exceeds/);
  assert.throws(() => boundedSurfaceModule(testModule({ memory: [3, 1, 1] })), /unsupported memory limits/);
  assert.throws(() => boundedSurfaceModule(testModule({ imports: true })), /imports are not allowed/);
  assert.throws(() => boundedSurfaceModule(testModule({ start: true })), /start function is not allowed/);
  assert.throws(() => boundedSurfaceModule(testModule({ wrongSignature: true })), /signature: blood_alloc/);
  assert.throws(() => boundedSurfaceModule(new Uint8Array(MAX_WASM_BYTES + 1)), /at most 8 MiB/);
  assert.throws(() => boundedSurfaceModule(bytes.subarray(0, bytes.length - 1)), /truncated section/);
});

const executablePath = process.env.YALLMO_TEST_CHROMIUM_EXECUTABLE;
const switchesPath = process.env.YALLMO_SWITCHES_WASM;
const workerFile = /^blood-ui-worker-[\w-]+\.js$/;

test('Blood UI in a Chromium page with packaged asset CSP', { skip: !executablePath }, async t => {
  const root = fileURLToPath(new URL('.', import.meta.url));
  const outDir = await mkdtemp(join(tmpdir(), 'yallmo-blood-ui-test-'));
  t.after(() => rm(outDir, { recursive: true, force: true }));
  await build({ root, configFile: false, logLevel: 'error', build: {
    outDir, rollupOptions: { input: { 'blood-ui-test-entry': join(root, 'blood-ui-bootstrap.js') } },
  } });
  const assets = await readdir(join(outDir, 'assets'));
  const entry = assets.find(file => file.startsWith('blood-ui-test-entry-') && file.endsWith('.js'));
  assert.ok(entry && assets.some(file => workerFile.test(file)));
  assert.match(await readFile(join(outDir, 'assets', 'blood-ui-LICENSE.txt'), 'utf8'), /Copyright \(c\) 2026 Anomaly/);
  const html = `<!doctype html><meta charset="utf-8"><title>Blood UI runtime test</title>
    <script type="module" src="/assets/${entry}"></script>
    <button id="before">Before</button><main id="view"></main><button id="after">After</button>`;
  const server = createServer(async (req, res) => {
    if (req.url === '/') {
      res.writeHead(200, { 'Content-Type': 'text/html', 'Content-Security-Policy':
        "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; base-uri 'none'" });
      res.end(html);
      return;
    }
    const file = (req.url ?? '').slice('/assets/'.length);
    if (!req.url?.startsWith('/assets/') || !assets.includes(file)) { res.writeHead(404).end(); return; }
    res.setHeader('Content-Type', file.endsWith('.css') ? 'text/css' : 'text/javascript');
    if (workerFile.test(file)) res.setHeader('Content-Security-Policy',
      "default-src 'none'; script-src 'wasm-unsafe-eval'; connect-src 'none'; worker-src 'none'; base-uri 'none'; frame-ancestors 'none'");
    res.end(await readFile(join(outDir, 'assets', file)));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => server.close(resolve)));
  const browser = await chromium.launch({ executablePath });
  t.after(() => browser.close());
  const origin = `http://127.0.0.1:${server.address().port}`;
  const open = async subtest => {
    const page = await browser.newPage({ reducedMotion: 'reduce' });
    subtest.after(() => page.close());
    await page.goto(origin);
    await page.waitForFunction(() => window.YallmoBloodUI);
    return page;
  };
  const run = (page, bytes, stop = false) => page.evaluate(({ base64, stop }) => {
    window.runtimeErrors = [];
    const artifact = Uint8Array.from(atob(base64), char => char.charCodeAt(0));
    window.exited = false;
    window.runtime = window.YallmoBloodUI.mount(document.querySelector('#view'), artifact,
      err => window.runtimeErrors.push(err), () => { window.exited = true; });
    if (stop) window.runtime.stop();
    return [typeof window.runtime.stop, artifact.byteLength];
  }, { base64: Buffer.from(bytes).toString('base64'), stop });
  const view = page => page.locator('#view > .blood-ui-surface');
  const error = page => page.evaluate(() => window.runtimeErrors);

  await t.test('rejects invalid frames, version mismatches, and traps and cleans the mount', async subtest => {
    const page = await open(subtest);
    for (const [mode, message] of [
      ['large-frame', 'quads limit'], ['version', 'Unsupported ui_web ABI'], ['trap', 'unreachable'],
      ...['tris', 'icons', 'images', 'glyphs'].map(field => [field, `does not support the ${field} plane`]),
    ]) {
      await run(page, testModule({ mode }));
      await expect.poll(() => error(page)).toEqual([expect.stringContaining(message)]);
      await expect(view(page)).toHaveCount(0);
      await expect.poll(() => page.workers().length).toBe(0);
    }
  });

  await t.test('guest exit clears the mount and reports a normal exit', async subtest => {
    const page = await open(subtest);
    await run(page, testModule({ mode: 'quit' }));
    await page.waitForFunction(() => window.exited, null, { timeout: 5000 });
    await expect(view(page)).toHaveCount(0);
    assert.deepEqual(await error(page), []);
  });

  await t.test('Stop is immediate during lazy startup or a running worker; stale failures are ignored', async subtest => {
    const page = await open(subtest);
    const bytes = testModule({ mode: 'open-loop' });
    assert.deepEqual(await run(page, bytes, true), ['function', bytes.length]);
    await expect(view(page)).toHaveCount(0);
    assert.deepEqual(await error(page), []);
    await run(page, bytes);
    await expect.poll(() => page.workers().length).toBe(1);
    await page.evaluate(() => { window.runtime.stop(); window.runtime.stop(); });
    await expect.poll(() => page.workers().length).toBe(0);
    await expect(view(page)).toHaveCount(0);
    await run(page, testModule());
    await expect(view(page)).toHaveJSProperty('tabIndex', 0);
    assert.deepEqual(await error(page), []);
    await page.locator('#view').evaluate(node => node.remove());
    await expect.poll(() => page.workers().length).toBe(0);
    assert.deepEqual(await error(page), []);
  });

  await t.test('a stuck guest frame times out while the page stays responsive', async subtest => {
    const page = await open(subtest);
    await run(page, testModule({ mode: 'step-loop' }));
    await expect(view(page)).toHaveJSProperty('tabIndex', 0);
    await view(page).focus();
    await page.keyboard.press('r');
    await page.getByRole('button', { name: 'After' }).focus();
    await expect(page.getByRole('button', { name: 'After' })).toBeFocused();
    await expect.poll(() => error(page)).toEqual(['Blood UI frame timed out']);
    await expect(view(page)).toHaveCount(0);
    await expect.poll(() => page.workers().length).toBe(0);
  });

  await t.test('real Blood switches use mouse, Tab, stable focus, disabled ARIA and local-only input', { skip: !switchesPath }, async subtest => {
    const page = await open(subtest);
    await run(page, await readFile(switchesPath));
    const speech = page.getByRole('switch', { name: 'Clean up speech' });
    const aliases = page.getByRole('switch', { name: 'Show aliases' });
    await expect(speech).toBeChecked();
    const requests = [];
    page.on('request', request => requests.push(request.url()));
    await page.getByRole('button', { name: 'Before' }).focus();
    await page.keyboard.press('Tab');
    await expect(speech).toBeFocused();
    await page.keyboard.press('r');
    await expect.poll(async () => (await speech.boundingBox()).y - (await aliases.boundingBox()).y).toBeGreaterThan(0);
    await expect(speech).toBeFocused();
    await page.keyboard.press('Space');
    await expect(speech).not.toBeChecked();
    const { x, y, width, height } = await aliases.boundingBox();
    await page.mouse.click(x + width / 2, y + height / 2); // Real coordinate hit test, not synthetic DOM click.
    await expect(aliases).toBeChecked();
    await expect(aliases).toBeFocused();
    await page.keyboard.press('d');
    await expect(aliases).toBeDisabled();
    expect(requests).toEqual([]);
    expect(await error(page)).toEqual([]);
  });
});
