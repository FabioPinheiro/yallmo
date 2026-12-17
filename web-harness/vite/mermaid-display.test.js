import test from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { createDiagramDisplay } from './mermaid-display.js';
import { sandboxDocument } from './mermaid-document.js';
const script = { source: '/* trusted */', hash: 'sha256-' + 'A'.repeat(43) + '=' };

function fixture() {
  const { window } = new JSDOM('<!doctype html><body></body>', { url: 'https://app.test/' });
  let channel;
  window.MessageChannel = class {
    constructor() {
      this.port1 = { onmessage: null, start() {}, closed: false, messages: [], close() { this.closed = true; }, postMessage(data) { this.messages.push(data); } };
      this.port2 = { closed: false, close() { this.closed = true; } }; channel = this;
    }
  };
  return { window, get channel() { return channel; } };
}

test('document allows only an exact build hash, no resources, no diagram script permissions', () => {
  const doc = sandboxDocument(script, '<svg><text>Label</text></svg>');
  assert.ok(doc.indexOf('Content-Security-Policy') < doc.indexOf('<svg'));
  assert.ok(doc.includes(`script-src '${script.hash}'`));
  for (const type of ['img', 'font', 'connect', 'frame', 'object']) assert.ok(doc.includes(`${type}-src 'none'`));
  assert.doesNotMatch(doc, /unsafe-eval|script-src[^;]*unsafe-inline|<img|user-scalable=no|touch-action:none/);
  assert.throws(() => sandboxDocument({ source: 'bad', hash: 'unsafe-inline' }));
});

test('private display port accepts only mode-specific actions and closes on unmount', () => {
  const f = fixture(); let opened = 0; let failed = 0;
  const display = createDiagramDisplay(f.window, '<svg/>', 'Selectable diagram', script, 'preview', () => opened++, () => failed++);
  assert.equal(display.element.getAttribute('sandbox'), 'allow-scripts');
  assert.equal(display.element.referrerPolicy, 'no-referrer');
  f.channel.port1.onmessage({ data: 'open' });
  assert.equal(opened, 0);
  f.channel.port1.onmessage({ data: 'connected' });
  assert.deepEqual(f.channel.port1.messages, [{ mode: 'preview' }]);
  f.channel.port1.onmessage({ data: 'ready' });
  f.channel.port1.onmessage({ data: 'close' });
  assert.equal(opened, 0);
  f.channel.port1.onmessage({ data: 'open' });
  assert.equal(opened, 1);
  const lateMessage = f.channel.port1.onmessage;
  display.dispose(); display.dispose();
  assert.ok(f.channel.port1.closed && f.channel.port2.closed);
  assert.equal(f.channel.port1.onmessage, null);
  lateMessage({ data: 'open' });
  assert.equal(opened, 1);
  assert.equal(failed, 0);
});


test('display mirrors the embedding scheme and keeps document/SVG canvases transparent', () => {
  for (const scheme of ['dark', 'light', 'light dark']) {
    const f = fixture();
    f.window.document.documentElement.style.colorScheme = scheme;
    const display = createDiagramDisplay(f.window,
      '<svg style="background:white"><rect fill="#fff3cd"/><text>Label</text></svg>',
      'Diagram', script, 'preview', () => {}, () => {});
    const doc = new JSDOM(display.element.srcdoc).window.document;
    const css = doc.querySelector('style').textContent;
    assert.ok(css.includes(`:root{color-scheme:${scheme}}`));
    assert.match(css, /html,body\{[^}]*background:transparent!important/);
    assert.match(css, /body>svg\{[^}]*background:transparent!important/);
    assert.equal(doc.querySelector('rect').getAttribute('fill'), '#fff3cd');
    display.dispose();
  }
});


function timers(window) {
  const pending = new Map();
  let id = 0;
  window.setTimeout = callback => { pending.set(++id, callback); return id; };
  window.clearTimeout = id => pending.delete(id);
  return pending;
}

test('invalid display runtime/mode cannot allocate channels, timers or frames', () => {
  for (const [runtime, mode, reason] of [[null, 'preview', 'runtime-invalid'], [script, 'unknown', 'display-setup-failed']]) {
    const f = fixture();
    const pending = timers(f.window);
    assert.throws(() => createDiagramDisplay(f.window, '<svg/>', 'Diagram', runtime, mode, () => {}, () => assert.fail('late callback')),
      error => error.reason === reason);
    assert.equal(f.channel, undefined);
    assert.equal(pending.size, 0);
    assert.equal(f.window.document.querySelector('iframe'), null);
  }
});

test('display construction failure immediately closes owned channels and clears its timer', () => {
  for (const failure of ['start', 'srcdoc']) {
    const f = fixture();
    const pending = timers(f.window);
    if (failure === 'start') {
      const Channel = f.window.MessageChannel;
      f.window.MessageChannel = class extends Channel {
        constructor() { super(); this.port1.start = () => { throw Error('private details'); }; }
      };
    } else {
      Object.defineProperty(f.window.HTMLIFrameElement.prototype, 'srcdoc', { set() { throw Error('private details'); } });
    }
    assert.throws(() => createDiagramDisplay(f.window, '<svg/>', 'Diagram', script, 'preview', () => {}, () => assert.fail('late callback')),
      error => error.reason === 'display-setup-failed' && !error.message.includes('private'));
    assert.ok(f.channel.port1.closed && f.channel.port2.closed);
    assert.equal(f.channel.port1.onmessage, null);
    assert.equal(pending.size, 0);
    assert.equal(f.window.document.querySelector('iframe'), null);
  }
});

test('display timeout, load, transfer, send and runtime failures clean up before notifying once', () => {
  for (const [failure, reason] of [
    ['timeout', 'display-timeout'], ['load', 'display-load-failed'],
    ['transfer', 'display-setup-failed'], ['send', 'display-setup-failed'],
    ['runtime', 'display-protocol-failed'],
  ]) {
    const f = fixture();
    const pending = timers(f.window);
    const errors = [];
    const display = createDiagramDisplay(f.window, '<svg/>', 'Diagram', script, 'preview', () => assert.fail('premature action'), error => {
      assert.ok(f.channel.port1.closed && f.channel.port2.closed);
      assert.equal(pending.size, 0);
      assert.equal(display.element.isConnected, false);
      errors.push(error.reason);
    });
    f.window.document.body.append(display.element);
    const lateMessage = f.channel.port1.onmessage;
    if (failure === 'timeout') [...pending.values()][0]();
    if (failure === 'load') display.element.onerror();
    if (failure === 'transfer') {
      display.element.contentWindow.postMessage = () => { throw Error('secret'); };
      display.element.onload();
    }
    if (failure === 'send') {
      f.channel.port1.postMessage = () => { throw Error('secret'); };
      lateMessage({ data: 'connected' });
    }
    if (failure === 'runtime') lateMessage({ data: 'error' });
    lateMessage({ data: 'open' });
    lateMessage({ data: 'error' });
    display.dispose();
    assert.deepEqual(errors, [reason], failure);
  }
});

test('display actions cannot arrive between connected and ready', () => {
  const f = fixture(); let opened = 0;
  const display = createDiagramDisplay(f.window, '<svg/>', 'Diagram', script, 'preview', () => opened++, () => assert.fail('unexpected failure'));
  f.channel.port1.onmessage({ data: 'connected' });
  f.channel.port1.onmessage({ data: 'open' });
  assert.equal(opened, 0);
  f.channel.port1.onmessage({ data: 'ready' });
  f.channel.port1.onmessage({ data: 'open' });
  assert.equal(opened, 1);
  display.dispose();
});
