import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const html = readFileSync(new URL('./vosk.html', import.meta.url), 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)[1];

function page(t, getMicrophone, model = 'external') {
  const elements = Object.fromEntries(['url', 'hotwords', 'language', 'model-note', 'start', 'stop', 'clear', 'status', 'transcript']
    .map(id => [id, { value: '', textContent: '', disabled: false }]));
  elements.url.value = 'ws://localhost:2700';
  elements.language.value = 'en';
  const track = { stopped: false, stop() { this.stopped = true; } };
  const stream = { getTracks: () => [track] };
  const nodes = [];
  const contexts = [];
  const sockets = [];
  class AudioContext {
    constructor() { this.sampleRate = 16000; this.state = 'running'; contexts.push(this); }
    async resume() {}
    async close() { this.state = 'closed'; }
    createMediaStreamSource() { return { connect() {}, disconnect() {} }; }
    createScriptProcessor() {
      const node = { connect() {}, disconnect() {} };
      nodes.push(node);
      return node;
    }
  }
  class WebSocket {
    static OPEN = 1;
    static CLOSING = 2;
    constructor(url) { this.url = url; this.readyState = 0; this.bufferedAmount = 0; this.sent = []; sockets.push(this); }
    send(data) { this.sent.push(data); }
    open() { this.readyState = 1; this.onopen(); }
    message(data) { this.onmessage({ data: JSON.stringify(data) }); }
    close() { this.readyState = 3; this.onclose?.({ code: 1000 }); }
  }
  let unload;
  vm.runInNewContext(script, {
    document: { getElementById: id => elements[id], documentElement: { dataset: { model } } },
    navigator: { mediaDevices: { getUserMedia: getMicrophone || (async () => stream) } },
    window: { addEventListener: (_, handler) => { unload = handler; } },
    AudioContext, WebSocket, setTimeout, clearTimeout, console,
  });
  t.after(() => unload());
  return { elements, sockets, nodes, track, stream, contexts };
}

test('streams PCM16, revises partials, and waits for final results after Stop', async t => {
  const p = page(t);
  await p.elements.start.onclick();
  const ws = p.sockets[0];
  ws.open();
  assert.deepEqual(JSON.parse(ws.sent[0]), { config: { sample_rate: 16000 } });
  p.nodes[0].onaudioprocess({ inputBuffer: { getChannelData: () => [-1, 0, 1] } });
  const pcm = new DataView(ws.sent[1]);
  assert.deepEqual([0, 2, 4].map(i => pcm.getInt16(i, true)), [-32768, 0, 32767]);
  ws.message({ partial: 'hello there' });
  ws.message({ partial: 'hello world' });
  assert.equal(p.elements.transcript.value, 'hello world');
  ws.message({ text: 'hello world' });
  ws.message({ partial: 'next' });
  assert.equal(p.elements.transcript.value, 'hello world\nnext');
  p.elements.stop.onclick();
  assert.equal(p.track.stopped, true);
  assert.equal(ws.sent.at(-1), '{"eof" : 1}');
  assert.equal(p.elements.start.disabled, true);
  // An in-flight partial must not prematurely close the socket after Stop.
  ws.message({ partial: 'next sentence' });
  assert.equal(ws.readyState, 1);
  ws.message({ text: 'next sentence' });
  ws.close();
  assert.equal(p.elements.transcript.value, 'hello world\nnext sentence\n');
  assert.equal(p.elements.start.disabled, false);
  assert.equal(p.elements.status.textContent, 'Stopped.');
  p.elements.clear.onclick();
  assert.equal(p.elements.transcript.value, '');
});

test('optional hotwords are sent with config and server errors release capture', async t => {
  const p = page(t);
  p.elements.hotwords.value = ' Yallmo\n\nScala.js\nZIO ';
  await p.elements.start.onclick();
  const ws = p.sockets[0];
  ws.open();
  assert.deepEqual(JSON.parse(ws.sent[0]), {
    config: { sample_rate: 16000, hotwords: ['Yallmo', 'Scala.js', 'ZIO'] },
  });
  ws.message({ error: 'Test server already has an active client' });
  assert.equal(p.track.stopped, true);
  assert.equal(p.elements.hotwords.disabled, false);
  assert.equal(p.elements.status.textContent, 'Test server already has an active client');
});

test('multilingual model sends Portuguese selection and disables unsupported hints', async t => {
  const p = page(t, undefined, 'nemotron-multilingual');
  assert.equal(p.elements.hotwords.disabled, true);
  p.elements.language.value = 'pt-PT';
  p.elements.hotwords.value = 'leftover hint';
  await p.elements.start.onclick();
  const ws = p.sockets[0];
  ws.open();
  assert.deepEqual(JSON.parse(ws.sent[0]), { config: { sample_rate: 16000, language: 'pt-PT' } });
  assert.equal(p.elements.language.disabled, true);
  p.elements.stop.onclick();
  ws.message({ text: 'Olá, isto é um teste.' });
  ws.close();
  assert.equal(p.elements.transcript.value, 'Olá, isto é um teste.\n');
  assert.equal(p.elements.language.disabled, false);
  assert.equal(p.elements.hotwords.disabled, true);
});

test('denied microphone releases the audio context and restores controls', async t => {
  const p = page(t, async () => { throw new Error('Permission denied'); });
  await p.elements.start.onclick();
  assert.equal(p.elements.status.textContent, 'Permission denied');
  assert.equal(p.contexts[0].state, 'closed');
  assert.equal(p.elements.start.disabled, false);
  assert.equal(p.sockets.length, 0);
});

test('Stop during permission prompt releases a late microphone grant', async t => {
  let grant;
  const p = page(t, () => new Promise(resolve => { grant = resolve; }));
  const starting = p.elements.start.onclick();
  await new Promise(resolve => setImmediate(resolve));
  p.elements.stop.onclick();
  grant(p.stream);
  await starting;
  assert.equal(p.track.stopped, true);
  assert.equal(p.sockets.length, 0);
  assert.equal(p.elements.start.disabled, false);
});

test('a backed-up connection stops capture instead of accumulating audio', async t => {
  const p = page(t);
  await p.elements.start.onclick();
  const ws = p.sockets[0];
  ws.open();
  ws.bufferedAmount = 32001;
  p.nodes[0].onaudioprocess({ inputBuffer: { getChannelData: () => [0] } });
  assert.equal(p.track.stopped, true);
  assert.equal(ws.readyState, 3);
  assert.match(p.elements.status.textContent, /cannot keep up/);
});
