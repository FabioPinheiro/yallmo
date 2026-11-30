import { test, expect } from '@playwright/test';
import fs from 'node:fs/promises';
import { createHash } from 'node:crypto';

const required = ['YALLMO_LIVE_AUDIO_URL', 'YALLMO_SHERPA_READY_URL', 'YALLMO_LIVE_USERNAME',
  'YALLMO_LIVE_PASSWORD', 'YALLMO_LIVE_CHAT_AGENT', 'YALLMO_LIVE_EN_WAV', 'YALLMO_LIVE_PT_WAV'];
test.beforeAll(async () => {
  if (required.some(name => !process.env[name])) throw new Error(`Required integration environment: ${required.join(', ')}`);
  if (process.env.PWDEBUG || process.env.DEBUG) throw new Error('Disable Playwright payload/debug logging for this harness');
  const ready = await fetch(process.env.YALLMO_SHERPA_READY_URL).then(response => response.json());
  expect(ready.version === 1 && ready.ready === true && typeof ready.model === 'string').toBe(true);
});

async function open(page, fixture) {
  const wav = (await fs.readFile(fixture)).toString('base64');
  await page.addInitScript(encoded => {
    window.__syntheticActive = 0;
    window.__streamingWorklets = 0;
    const NativeNode = window.AudioWorkletNode;
    window.AudioWorkletNode = class extends NativeNode {
      constructor(context, name, options) { super(context, name, options); if (name === 'streaming-capture') window.__streamingWorklets++; }
    };
    // Only microphone input is synthetic: AudioContext, WorkletNode, worklet DSP and network remain real.
    navigator.mediaDevices.getUserMedia = async () => {
      const context = new AudioContext();
      const activation = context.resume(); // Called synchronously by the user-click capture path.
      const bytes = Uint8Array.from(atob(encoded), c => c.charCodeAt(0));
      const audio = await context.decodeAudioData(bytes.buffer);
      await activation;
      const destination = context.createMediaStreamDestination();
      const source = context.createBufferSource(); source.buffer = audio; source.loop = true;
      // Include leading silence: empty recognition updates must not cause the
      // test to stop before meaningful speech, or before the whole fixture plays.
      const start = context.currentTime + 1;
      window.__fixtureAudioContext = context;
      window.__fixtureEndTime = start + audio.duration;
      source.connect(destination); source.start(start);
      window.__syntheticActive++;
      let closed = false;
      for (const track of destination.stream.getTracks()) {
        const stop = track.stop.bind(track);
        track.stop = () => { stop(); if (!closed) { closed = true; window.__syntheticActive--; source.stop(); context.close().catch(() => {}); } };
      }
      return destination.stream;
    };
  }, wav);
  const metrics = { append: 0, finish: 0, cancel: 0, partial: 0, nonemptyPartial: 0, final: 0, completed: 0, cancelled: 0, persisting: 0, autoTurns: 0, saved: null, agentId: null };
  const pcm = createHash('sha256'); let pcmBytes = 0; let primary;
  page.on('websocket', socket => {
    if (!socket.url().endsWith('/rpc') || primary) return;
    primary = socket;
    socket.on('framesent', ({ payload }) => {
      const frame = JSON.parse(String(payload));
      if (frame.method === 'audio.append') { const data = Buffer.from(frame.params.dataBase64, 'base64'); pcm.update(data); pcmBytes += data.length; metrics.append++; }
      if (frame.method === 'audio.start') metrics.agentId = frame.params.agentId;
      if (frame.method === 'audio.finish') metrics.finish++;
      if (frame.method === 'audio.cancel') metrics.cancel++;
      if (frame.method === 'turn.submit') metrics.autoTurns++;
    });
    socket.on('framereceived', ({ payload }) => {
      const frame = JSON.parse(String(payload));
      if (frame.method !== 'audio.update') return;
      const update = frame.params.update;
      if (update.TextPartial) {
        metrics.partial++;
        if (update.TextPartial.text.trim()) metrics.nonemptyPartial++;
      }
      if (update.TextFinal) metrics.final++;
      if (update === 'Persisting' || (typeof update === 'object' && 'Persisting' in update)) metrics.persisting++;
      if (update === 'Cancelled' || (typeof update === 'object' && 'Cancelled' in update)) metrics.cancelled++;
      if (update.Completed) { metrics.completed++; metrics.saved = update.Completed.storage?.Saved?.blobId ?? null; }
    });
  });
  await page.goto(process.env.YALLMO_LIVE_AUDIO_URL);
  // Evaluate arguments are not locator-fill call-log values; do not type secrets into test steps/artifacts.
  const signedIn = await page.evaluate(async credentials => {
    const response = await fetch('/auth/login', { method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', 'X-Yallmo-CSRF': '1' }, body: JSON.stringify(credentials) });
    return response.ok;
  }, { username: process.env.YALLMO_LIVE_USERNAME, password: process.env.YALLMO_LIVE_PASSWORD });
  expect(signedIn).toBe(true);
  await page.reload();
  await expect(page.locator('.live-voice-controls')).toBeVisible();
  await expect(page.locator('.connection-status')).toBeHidden();
  // DOM order is also keyboard focus order, including when controls wrap on mobile.
  const toolbarOrder = await page.locator('.toolbar').evaluate(toolbar => {
    const selectors = ['#username', '.keyboard-help', '.live-language-control select',
      '#live-dictation', '#auto-read', '#configured-agent', '#reconnect'];
    const controls = selectors.map(selector => toolbar.querySelector(selector));
    return controls.every((control, index) => control && (index === 0 ||
      Boolean(controls[index - 1].compareDocumentPosition(control) & Node.DOCUMENT_POSITION_FOLLOWING)));
  });
  expect(toolbarOrder).toBe(true);
  const agentPicker = page.getByLabel('Live transcription agent', { exact: true });
  if (await agentPicker.locator('option').count() > 2) {
    await page.getByRole('button', { name: 'Toggle live dictation preview', exact: true }).click();
    await agentPicker.selectOption(process.env.YALLMO_LIVE_TRANSCRIBER || 'Transcriber-SherpaOnnx');
  }
  // Independent authenticated connection for concurrent chat execution/subscriptions and retained-WAV reads.
  await page.evaluate(async () => {
    const socket = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/rpc`);
    await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = () => reject(new Error('Test RPC connect failed')); });
    const pending = new Map(); let next = 0;
    window.__chatEvents = 0;
    socket.onmessage = ({ data }) => {
      const message = JSON.parse(data);
      if (message.method === 'events.update') window.__chatEvents++;
      if (message.id && pending.has(message.id)) {
        const { resolve, reject } = pending.get(message.id); pending.delete(message.id);
        if (message.error) reject(new Error(`Test RPC rejected code=${message.error.code}`)); else resolve(message.result);
      }
    };
    window.__testRpc = (method, params) => new Promise((resolve, reject) => {
      const id = `integration-${++next}`; pending.set(id, { resolve, reject });
      socket.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }));
    });
    window.__testSocket = socket;
    const initialized = await window.__testRpc('initialize', { clientName: 'live-integration' });
    window.__testActor = initialized.identity.agentIds.find(id => id.startsWith('web-user-'));
    await window.__testRpc('events.subscribe', { nonce: 'integration-events', scope: { kind: 'all' } });
  });
  return { metrics, pcm, bytes: () => pcmBytes };
}

for (const [language, variable] of [['en', 'YALLMO_LIVE_EN_WAV'], ['pt-PT', 'YALLMO_LIVE_PT_WAV']]) {
  test(`real worklet/RPC/engine ${language}: concurrent chat, live partials, final transcript and exact retained WAV`, async ({ page }) => {
    const h = await open(page, process.env[variable]);
    await page.locator('#chat-composer').fill('draft marker ');
    await page.getByLabel('Live dictation language').selectOption(language);
    await page.getByRole('button', { name: 'Live dictation', exact: true }).click();
    await expect.poll(() => h.metrics.nonemptyPartial > 0 && h.metrics.append > 0, { timeout: 20000 }).toBe(true);
    await expect(page.locator('.toolbar .live-voice-controls')).toBeVisible();
    await expect(page.locator('.composer .live-voice-controls')).toHaveCount(0);
    const toggle = page.locator('#live-dictation');
    const preview = page.getByRole('region', { name: 'Live dictation preview', exact: true });
    await expect(toggle).toHaveAttribute('aria-pressed', 'true');
    expect(h.metrics.agentId === (process.env.YALLMO_LIVE_TRANSCRIBER || 'Transcriber-SherpaOnnx')).toBe(true);
    const initialPanel = await preview.boundingBox();
    const buttonBox = await toggle.boundingBox();
    const languageBox = await page.getByLabel('Live dictation language').boundingBox();
    const autoReadBox = await page.locator('#auto-read').boundingBox();
    const agentBox = await page.locator('#configured-agent').boundingBox();
    const reconnectBox = await page.locator('#reconnect').boundingBox();
    expect(agentBox !== null && reconnectBox !== null).toBe(true);
    expect(initialPanel !== null && buttonBox !== null && languageBox !== null && autoReadBox !== null).toBe(true);
    expect(languageBox.x < buttonBox.x && autoReadBox.x >= buttonBox.x + buttonBox.width
      && Math.abs(autoReadBox.y - buttonBox.y) < 3).toBe(true);
    expect(agentBox.x >= autoReadBox.x + autoReadBox.width
      && reconnectBox.x >= agentBox.x + agentBox.width
      && Math.abs(reconnectBox.y - buttonBox.y) < 3).toBe(true);
    expect(Math.abs(initialPanel.x + initialPanel.width - buttonBox.x - buttonBox.width) < 2).toBe(true);
    expect(initialPanel.y >= buttonBox.y + buttonBox.height && initialPanel.width <= 420).toBe(true);
    expect(h.metrics.finish === 0 && h.metrics.persisting === 0).toBe(true);
    const chat = page.evaluate(async agentId => {
      const result = await window.__testRpc('turn.submit', { target: { kind: 'new' }, agentId,
        task: { prompt: 'Reply briefly with OK.' }, actingAgentId: window.__testActor });
      return result.status === 'succeeded';
    }, process.env.YALLMO_LIVE_CHAT_AGENT);
    await page.waitForFunction(() => window.__fixtureAudioContext.currentTime >= window.__fixtureEndTime + 0.3);
    await page.getByRole('button', { name: 'Stop live dictation', exact: true }).click();
    await expect.poll(() => page.evaluate(() => window.__syntheticActive === 0)).toBe(true);
    await expect.poll(() => h.metrics.completed === 1, { timeout: 60000 }).toBe(true);
    expect(await chat).toBe(true);
    await expect(toggle).toHaveAttribute('aria-pressed', 'false');
    const finalPanel = await preview.boundingBox();
    expect(finalPanel !== null && Math.abs(finalPanel.width - initialPanel.width) < 1
      && Math.abs(finalPanel.height - initialPanel.height) < 1).toBe(true);
    expect(await page.evaluate(() => window.__chatEvents > 0 && window.__streamingWorklets === 1)).toBe(true);
    expect(h.metrics.final > 0 && h.metrics.finish === 1 && h.metrics.autoTurns === 0 && !!h.metrics.saved).toBe(true);
    await expect.poll(() => page.locator('#chat-composer').evaluate(node => node.value.startsWith('draft marker ') && node.value.length > 'draft marker '.length)).toBe(true);
    const wav = await page.evaluate(async blobId => {
      const chunks = []; let offset = 0;
      for (;;) {
        const value = await window.__testRpc('blobs.read', { blobId, offset, maxBytes: 65536 });
        chunks.push(value.dataBase64); offset += atob(value.dataBase64).length;
        if (value.eof) return chunks;
      }
    }, h.metrics.saved);
    const bytes = Buffer.concat(wav.map(value => Buffer.from(value, 'base64')));
    expect(bytes.toString('ascii', 0, 4) === 'RIFF' && bytes.readUInt32LE(24) === 16000 && bytes.length === h.bytes() + 44).toBe(true);
    expect(createHash('sha256').update(bytes.subarray(44)).digest('hex') === h.pcm.digest('hex')).toBe(true);
    await page.evaluate(() => window.__testSocket.close());
  });
}

test('cancel stops the real worklet input without Finish, persistence or automatic chat submission', async ({ page }) => {
  const h = await open(page, process.env.YALLMO_LIVE_EN_WAV);
  const before = await page.evaluate(() => window.__testRpc('blobs.list', {}));
  await page.getByRole('button', { name: 'Live dictation', exact: true }).click();
  await expect.poll(() => h.metrics.append > 0 && h.metrics.nonemptyPartial > 0, { timeout: 20000 }).toBe(true);
  await page.getByRole('button', { name: 'Cancel live dictation', exact: true }).click();
  await expect.poll(() => page.evaluate(() => window.__syntheticActive === 0)).toBe(true);
  await expect.poll(() => h.metrics.cancelled > 0).toBe(true);
  const after = await page.evaluate(() => window.__testRpc('blobs.list', {}));
  expect(h.metrics.finish === 0 && h.metrics.completed === 0 && h.metrics.autoTurns === 0 && h.metrics.persisting === 0).toBe(true);
  expect(JSON.stringify(before) === JSON.stringify(after)).toBe(true);
  await page.evaluate(() => window.__testSocket.close());
});

test('compact toolbar preview stays within a mobile viewport and hiding it does not stop recording', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const h = await open(page, process.env.YALLMO_LIVE_EN_WAV);
  const toggle = page.locator('#live-dictation');
  const preview = page.getByRole('region', { name: 'Live dictation preview', exact: true });
  await page.getByRole('button', { name: 'Live dictation', exact: true }).click();
  await expect.poll(() => h.metrics.nonemptyPartial > 0, { timeout: 20000 }).toBe(true);
  const box = await preview.boundingBox();
  expect(box !== null && box.x >= 0 && box.x + box.width <= 390 && box.height <= 256).toBe(true);
  await page.getByRole('button', { name: 'Hide live dictation preview', exact: true }).click();
  await expect(preview).toBeHidden();
  await expect(toggle).toHaveAttribute('aria-pressed', 'true');
  expect(await page.evaluate(() => window.__syntheticActive === 1)).toBe(true);
  expect(h.metrics.cancel === 0 && h.metrics.finish === 0).toBe(true);
  const count = h.metrics.append;
  await expect.poll(() => h.metrics.append > count).toBe(true);
  await page.getByRole('button', { name: 'Toggle live dictation preview', exact: true }).click();
  await expect(preview).toBeVisible();
  expect(h.metrics.cancel === 0 && h.metrics.finish === 0).toBe(true);
  await page.getByRole('button', { name: 'Stop live dictation', exact: true }).click();
  await expect.poll(() => h.metrics.completed === 1, { timeout: 60000 }).toBe(true);
  await expect(preview).toBeVisible();
  await expect(toggle).toHaveAttribute('aria-pressed', 'false');
  expect(await page.evaluate(() => window.__syntheticActive === 0)).toBe(true);
  await page.getByRole('button', { name: 'Hide live dictation preview', exact: true }).click();
  await expect(preview).toBeHidden();
  await page.evaluate(() => window.__testSocket.close());
});


test('an explicitly selected second streaming agent applies its own language and non-retention policy', async ({ page }) => {
  test.skip(!process.env.YALLMO_LIVE_SECOND_TRANSCRIBER, 'Optional second agent: pt-PT default, persistAudio false');
  const h = await open(page, process.env.YALLMO_LIVE_EN_WAV);
  await page.getByLabel('Live transcription agent', { exact: true }).selectOption(process.env.YALLMO_LIVE_SECOND_TRANSCRIBER);
  await expect(page.getByLabel('Live dictation language', { exact: true })).toHaveValue('pt-PT');
  await page.getByRole('button', { name: 'Live dictation', exact: true }).click();
  await expect.poll(() => h.metrics.nonemptyPartial > 0, { timeout: 20000 }).toBe(true);
  expect(h.metrics.agentId === process.env.YALLMO_LIVE_SECOND_TRANSCRIBER).toBe(true);
  await page.getByRole('button', { name: 'Stop live dictation', exact: true }).click();
  await expect.poll(() => h.metrics.completed === 1, { timeout: 60000 }).toBe(true);
  expect(h.metrics.persisting === 0 && h.metrics.saved === null && h.metrics.autoTurns === 0).toBe(true);
  expect(await page.evaluate(() => window.__syntheticActive === 0)).toBe(true);
  await page.evaluate(() => window.__testSocket.close());
});
