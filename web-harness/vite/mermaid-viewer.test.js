import test from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { diagramViewer } from './mermaid-viewer.js';
const script = { source: '/* trusted */', hash: 'sha256-' + 'A'.repeat(43) + '=' };

test('clickable preview opens a document-only fullscreen with only Close; cleanup resets frames', () => {
  const { window } = new JSDOM('<!doctype html><body></body>', { url: 'https://app.test' });
  const channels = [];
  window.MessageChannel = class {
    constructor() {
      this.port1 = { onmessage: null, start() {}, close() {}, postMessage() {} }; this.port2 = { close() {} }; channels.push(this);
    }
  };
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.HTMLDialogElement.prototype.close = function () { this.open = false; this.dispatchEvent(new window.Event('close')); };
  const viewer = diagramViewer(window, '<svg/>', 'Diagram', [600, 300], script, () => true, () => assert.fail('unavailable'));
  window.document.body.append(viewer.element);
  assert.equal(viewer.element.querySelector('button, img'), null);
  viewer.element.click();
  const dialog = window.document.querySelector('dialog');
  assert.equal(dialog.open, true);
  assert.equal(dialog.querySelectorAll('button').length, 1);
  assert.equal(dialog.querySelector('button').getAttribute('aria-label'), 'Close diagram');
  assert.equal(dialog.querySelector('img, nav, [aria-pressed]'), null);
  dialog.close();
  assert.equal(dialog.querySelector('iframe'), null);
  viewer.element.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Enter' }));
  assert.equal(dialog.open, true);
  viewer.dispose(); viewer.dispose();
  assert.equal(window.document.querySelector('dialog, iframe'), null);
  viewer.element.click();
  assert.equal(window.document.querySelector('dialog'), null);
});


test('fullscreen setup failure disposes its frame and reports a safe reason rather than throwing from a click', () => {
  const { window } = new JSDOM('<!doctype html><body></body>', { url: 'https://app.test' });
  const channels = [];
  window.MessageChannel = class {
    constructor() {
      const port = () => ({ closed: false, onmessage: null, start() {}, close() { this.closed = true; }, postMessage() {} });
      this.port1 = port(); this.port2 = port(); channels.push(this);
    }
  };
  const errors = [];
  window.HTMLDialogElement.prototype.showModal = () => { throw Error('private details'); };
  const viewer = diagramViewer(window, '<svg/>', 'Diagram', [600, 300], script, () => true, error => errors.push(error.reason));
  window.document.body.append(viewer.element);
  viewer.element.click();
  assert.deepEqual(errors, ['display-setup-failed']);
  assert.equal(window.document.querySelector('dialog iframe'), null);
  assert.ok(channels[1].port1.closed && channels[1].port2.closed);
  viewer.dispose();
  assert.ok(channels[0].port1.closed && channels[0].port2.closed);
});
