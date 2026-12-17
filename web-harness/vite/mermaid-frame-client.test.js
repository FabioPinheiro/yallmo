import test from "node:test";
import assert from "node:assert/strict";
import { JSDOM } from "jsdom";
import { renderFrame } from "./mermaid-frame-client.js";
import { MAX_SVG } from "./mermaid-policy.js";

function fixture() {
  const { window } = new JSDOM('<!doctype html><body></body>', { url: 'https://app.test/' });
  let channel;
  window.MessageChannel = class {
    constructor() {
      const port = () => ({ closed: false, messages: [], close() { this.closed = true; }, start() {}, postMessage(data) { this.messages.push(data); } });
      this.port1 = port(); this.port2 = port(); channel = this;
    }
  };
  const controller = new window.AbortController();
  const start = (timeout = 1000) => renderFrame(window, 'flowchart LR\n A-->B', {}, controller.signal, { source: '/*trusted*/', hash: 'sha256-' + 'A'.repeat(43) + '=' }, timeout);
  return { window, controller, start, get channel() { return channel; } };
}

test('renderer uses an opaque sandbox and private port; only bounded SVG is returned', async () => {
  const f = fixture();
  const result = f.start();
  const frame = f.window.document.querySelector('iframe');
  assert.equal(frame.getAttribute('sandbox'), 'allow-scripts');
  assert.equal(frame.hasAttribute('srcdoc'), true);
  assert.equal(frame.hasAttribute('src'), false);
  assert.equal(frame.referrerPolicy, 'no-referrer');
  let handshake;
  frame.contentWindow.postMessage = (...args) => { handshake = args; };
  frame.onload();
  assert.deepEqual(handshake, ['yallmo-mermaid-render', '*', [f.channel.port2]]);
  f.channel.port1.onmessage({ data: { ready: true } });
  assert.deepEqual(f.channel.port1.messages, [{ source: 'flowchart LR\n A-->B', palette: {} }]);
  f.channel.port1.onmessage({ data: { ok: true, svg: '<svg/>' } });
  assert.equal(await result, '<svg/>');
  assert.equal(f.window.document.querySelector('iframe'), null);
  assert.ok(f.channel.port1.closed && f.channel.port2.closed);
});

test('cancelled, timed out and malformed replies remove the frame and close ports', async () => {
  for (const reason of ['abort', 'timeout', 'malformed', 'oversized', 'premature', 'load-error']) {
    const f = fixture();
    const result = f.start(reason === 'timeout' ? 1 : 1000);
    const rejected = assert.rejects(result);
    if (reason === 'abort') f.controller.abort();
    else if (reason === 'load-error') f.window.document.querySelector('iframe').onerror();
    else if (reason !== 'timeout') {
      if (reason !== 'premature') f.channel.port1.onmessage({ data: { ready: true } });
      f.channel.port1.onmessage({ data: reason === 'oversized' ? { ok: true, svg: 'x'.repeat(MAX_SVG + 1) } : { ok: true, svg: 123 } });
    }
    await rejected;
    assert.equal(f.window.document.querySelector('iframe'), null, reason);
    assert.ok(f.channel.port1.closed && f.channel.port2.closed, reason);
  }
  const f = fixture();
  f.controller.abort();
  await assert.rejects(f.start());
  assert.equal(f.window.document.querySelector('iframe'), null);
});


const runtime = { source: '/*trusted*/', hash: 'sha256-' + 'A'.repeat(43) + '=' };

function watchResources(f) {
  const pending = new Map();
  let id = 0;
  let listeners = 0;
  f.window.setTimeout = callback => { pending.set(++id, callback); return id; };
  f.window.clearTimeout = id => pending.delete(id);
  const signal = f.controller.signal;
  const add = signal.addEventListener.bind(signal);
  const remove = signal.removeEventListener.bind(signal);
  signal.addEventListener = (...args) => { if (args[0] === 'abort') listeners++; add(...args); };
  signal.removeEventListener = (...args) => { if (args[0] === 'abort') listeners--; remove(...args); };
  return () => { assert.equal(pending.size, 0); assert.equal(listeners, 0); };
}

test('invalid renderer metadata rejects without allocating timers, ports or abort listeners', async () => {
  const f = fixture();
  const assertReleased = watchResources(f);
  await assert.rejects(renderFrame(f.window, 'private source', {}, f.controller.signal, { source: 'bad', hash: 'bad' }),
    error => error.reason === 'runtime-invalid');
  assert.equal(f.channel, undefined);
  assert.equal(f.window.document.querySelector('iframe'), null);
  assertReleased();
});

test('renderer setup/transfer failures release all resources immediately with safe error codes', async () => {
  for (const failure of ['start', 'srcdoc', 'append', 'transfer', 'send']) {
    const f = fixture();
    const assertReleased = watchResources(f);
    const fail = () => { throw Error('PRIVATE_SOURCE'); };
    if (failure === 'start') {
      const Channel = f.window.MessageChannel;
      f.window.MessageChannel = class extends Channel { constructor() { super(); this.port1.start = fail; } };
    }
    if (failure === 'srcdoc') Object.defineProperty(f.window.HTMLIFrameElement.prototype, 'srcdoc', { set: fail });
    if (failure === 'append') f.window.document.body.append = fail;
    const result = renderFrame(f.window, 'PRIVATE_SOURCE', {}, f.controller.signal, runtime);
    const rejected = assert.rejects(result, error => error.reason === 'render-setup-failed' && !error.message.includes('PRIVATE_SOURCE'));
    const frame = f.window.document.querySelector('iframe');
    if (failure === 'transfer') { frame.contentWindow.postMessage = fail; frame.onload(); }
    if (failure === 'send') { f.channel.port1.postMessage = fail; f.channel.port1.onmessage({ data: { ready: true } }); }
    await rejected;
    assert.ok(f.channel.port1.closed && f.channel.port2.closed, failure);
    assert.equal(f.channel.port1.onmessage, null);
    assert.equal(f.window.document.querySelector('iframe'), null);
    assertReleased();
  }
});

test('renderer parse failures are distinct from transport/timeout failures without source excerpts', async () => {
  const f = fixture();
  const result = f.start();
  f.channel.port1.onmessage({ data: { ready: true } });
  f.channel.port1.onmessage({ data: { ok: false, message: 'PRIVATE_SOURCE' } });
  await assert.rejects(result, error => error.reason === 'renderer-failed' && !error.message.includes('PRIVATE_SOURCE'));
});
