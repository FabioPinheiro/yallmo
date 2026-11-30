import test from 'node:test';
import assert from 'node:assert/strict';
import { start } from './streaming-recorder.js';
const flush = async () => { for (let i = 0; i < 15; i++) await Promise.resolve(); };
const deferred = () => { let resolve, reject; const promise = new Promise((yes, no) => { resolve = yes; reject = no; }); return { promise, resolve, reject }; };
function harness(permission) {
  const timers = new Map(), lifecycle = new Map(), listeners = new Map();
  const h = { started: 0, completed: 0, errors: [], chunks: [], calls: [], timers, lifecycle };
  let id = 0;
  const track = { stopped: 0, addEventListener: (n, cb) => listeners.set(n, cb),
    removeEventListener: n => listeners.delete(n), stop() { this.stopped++; } };
  const stream = { getTracks: () => [track] };
  const link = () => ({ connect() {}, disconnect() {} });
  const env = {
    isSecureContext: true,
    navigator: { mediaDevices: { getUserMedia() { h.calls.push('permission'); return permission?.promise || Promise.resolve(stream); } } },
    AudioContext: class {
      state = 'running'; audioWorklet = { addModule: () => Promise.resolve() };
      resume() { h.calls.push('resume'); return Promise.resolve(); }
      createMediaStreamSource() { return link(); }
      createGain() { return { ...link(), gain: {} }; }
      close() { h.closed = true; return Promise.resolve(); }
    },
    AudioWorkletNode: class {
      constructor() { h.node = this; }
      connect() {} disconnect() {}
      port = { sent: [], postMessage(value) { this.sent.push(value); }, close() {} };
    },
    addEventListener: (n, cb) => lifecycle.set(n, cb), removeEventListener: n => lifecycle.delete(n),
    document: { addEventListener: (n, cb) => lifecycle.set(n, cb), removeEventListener: n => lifecycle.delete(n) },
    setTimeout(cb, ms) { timers.set(++id, { cb, ms }); return id; }, clearTimeout: id => timers.delete(id)
  };
  const callbacks = { onStarted: () => h.started++, onChunk: bytes => { h.chunks.push(bytes); return h.admission?.promise || Promise.resolve(); },
    onComplete: () => h.completed++, onError: message => h.errors.push(message) };
  h.begin = () => start(env, '/worklet.js', callbacks);
  h.message = data => h.node.port.onmessage?.({ data });
  h.fire = ms => [...timers.values()].find(v => v.ms === ms).cb();
  return Object.assign(h, { track, stream, listeners });
}

test('click owns permission; Stop closes tracks immediately, final flush waits for admission then completes', async () => {
  const h = harness(); const handle = h.begin();
  assert.deepEqual(h.calls, ['resume', 'permission']); await flush();
  h.message({ type: 'started' });
  h.admission = deferred();
  h.message({ type: 'chunk', buffer: new ArrayBuffer(3200) }); await flush();
  handle.stop(); assert.equal(h.track.stopped, 1);
  h.message({ type: 'complete' }); await flush(); assert.equal(h.completed, 0);
  h.admission.resolve(); await flush();
  assert.equal(h.completed, 1); assert.equal(h.chunks.length, 1); assert.equal(h.timers.size, 0);
});
test('pending capture is capped at ten chunks and fails explicitly without EOF', async () => {
  const h = harness(); h.admission = deferred(); h.begin(); await flush();
  for (let i = 0; i < 11; i++) h.message({ type: 'chunk', buffer: new ArrayBuffer(3200) });
  assert.equal(h.errors.length, 1); assert.equal(h.completed, 0); assert.equal(h.track.stopped, 1);
  h.admission.resolve(); await flush(); assert.equal(h.completed, 0);
});
test('late permission after cancel or timeout releases tracks; denial is sanitized', async () => {
  for (const timeout of [false, true]) {
    const permission = deferred(), h = harness(permission), handle = h.begin();
    if (timeout) h.fire(20000); else handle.cancel();
    permission.resolve(h.stream); await flush();
    assert.equal(h.track.stopped, 1); assert.equal(h.node, undefined); assert.equal(h.completed, 0);
  }
  const permission = deferred(), h = harness(permission); h.begin(); permission.reject(new Error('private'));
  await flush(); assert.equal(h.errors.length, 1); assert.ok(!h.errors[0].includes('private'));
});
test('pagehide, freeze, device loss and admission rejection release tracks without replay', async () => {
  for (const reason of ['pagehide', 'freeze', 'ended', 'admission']) {
    const h = harness(); h.begin(); await flush();
    if (reason === 'admission') {
      h.admission = deferred(); h.message({ type: 'chunk', buffer: new ArrayBuffer(2) }); await flush();
      h.admission.reject(new Error('private')); await flush();
    } else (h.lifecycle.get(reason) || h.listeners.get(reason))();
    assert.equal(h.errors.length, 1); assert.equal(h.completed, 0); assert.equal(h.track.stopped, 1);
  }
});
