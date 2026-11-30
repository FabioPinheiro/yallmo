import test from 'node:test';
import assert from 'node:assert/strict';
import { BoundedResampler } from './audio-core.js';

for (const rate of [16000, 44100, 48000, 96000]) {
  test(`streaming sink matches byte-exact batch golden at ${rate} Hz across chunk boundaries`, () => {
    const input = new Float32Array(rate * 2 + 19).map((_, i) => Math.sin(i * 0.07) * 0.7);
    const golden = new BoundedResampler(rate);
    golden.push([input]);
    const expected = golden.finish();
    const samples = [];
    const streaming = new BoundedResampler(rate, 480000, value => samples.push(value));
    for (let offset = 0; offset < input.length; offset += 127) streaming.push([input.subarray(offset, offset + 127)]);
    streaming.finish();
    assert.equal(streaming.samples, null, 'streaming does not allocate complete recording storage');
    assert.deepEqual(new Int16Array(samples), expected);
  });
}

test('real worklet flushes a final short chunk, credits are bounded and cancel never emits EOF', async () => {
  let Worklet;
  globalThis.sampleRate = 16000;
  globalThis.AudioWorkletProcessor = class { port = { postMessage: data => this.messages.push(data), onmessage: null }; messages = []; };
  globalThis.registerProcessor = (name, implementation) => { assert.equal(name, 'streaming-capture'); Worklet = implementation; };
  await import('./streaming-capture-worklet.js');
  const worklet = new Worklet();
  const block = new Float32Array(128).fill(0.25);
  for (let i = 0; i < 14; i++) worklet.process([[block]], []);
  worklet.port.onmessage({ data: 'stop' });
  const chunks = worklet.messages.filter(m => m.type === 'chunk');
  assert.deepEqual(chunks.map(c => c.buffer.byteLength), [3200, 384]);
  assert.equal(worklet.messages.at(-1).type, 'complete');
  const slow = new Worklet();
  for (let i = 0; i < 150; i++) slow.process([[block]], []);
  assert.equal(slow.messages.at(-1).type, 'error');
  assert.equal(slow.messages.filter(m => m.type === 'chunk').length, 10);
  const cancelled = new Worklet();
  cancelled.process([[block]], []);
  cancelled.port.onmessage({ data: 'cancel' });
  cancelled.port.onmessage({ data: 'stop' });
  assert.equal(cancelled.messages.some(m => m.type === 'complete'), false);
});
