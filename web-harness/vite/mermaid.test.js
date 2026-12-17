import test, { afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { createMarkdownRenderer } from './markdown.js';
import { DiagramFailure } from './mermaid-failure.js';
import { createMermaidEnhancer } from './mermaid.js';

const tick = () => new Promise(resolve => setImmediate(resolve));
const script = { source: '/* trusted test runtime */', hash: 'sha256-' + 'A'.repeat(43) + '=' };
const diagram = '```mermaid\nflowchart LR\n A[User]-->B[Agent]\n```';
const svg = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 50"><text>User → Agent</text></svg>';
const cleanups = [];
afterEach(() => { for (const cleanup of cleanups.splice(0)) cleanup(); });

function fixture(source = diagram, render = async () => svg) {
  const { window } = new JSDOM('<!doctype html><body></body>', { url: 'https://app.test/' });
  // The trusted runtime normally responds over its transferred port.
  window.MessageChannel = class {
    constructor() {
      this.port1 = { onmessage: null, start() {}, close() {}, postMessage() {} };
      this.port2 = { close() {} };
      queueMicrotask(() => {
        this.port1.onmessage?.({ data: 'connected' });
        this.port1.onmessage?.({ data: 'ready' });
      });
    }
  };
  const host = window.document.createElement('div');
  window.document.body.append(host);
  host.append(createMarkdownRenderer(window)(source));
  const calls = [];
  const warnings = [];
  window.console.warn = (...args) => warnings.push(args);
  const load = async () => ({ displayScript: script, render: async (...args) => { calls.push(args); return render(...args); } });
  const mount = (loader = load) => {
    const dispose = createMermaidEnhancer(window, loader)(host);
    cleanups.push(dispose);
    return dispose;
  };
  return { window, host, calls, warnings, mount };
}

test('closed Mermaid fences become selectable SVG documents, never images or app SVG', async () => {
  const f = fixture(diagram + '\n\n' + diagram);
  f.mount(); await tick();
  assert.equal(f.host.querySelectorAll('figure iframe').length, 2);
  assert.equal(f.host.querySelector('img, svg, button, pre, details'), null);
  assert.equal(f.calls.length, 2);
  assert.equal(f.host.querySelector('iframe').getAttribute('sandbox'), 'allow-scripts');
  assert.match(f.host.querySelector('iframe').srcdoc, /User → Agent/);
  assert.equal(f.host.querySelectorAll('[role=button][aria-haspopup=dialog]').length, 2);
});

test('plain Markdown and incomplete fences never load the renderer', async () => {
  for (const source of ['# Plain', '```mermaid\nflowchart LR\n A-->B']) {
    const f = fixture(source);
    f.mount(() => assert.fail('must not load')); await tick();
    assert.equal(f.host.querySelector('iframe, [role=status]'), null);
  }
});

test('SVG is sanitized before constructing a document; callbacks and navigation are removed', async () => {
  const f = fixture(diagram, async () => '<svg xmlns="http://www.w3.org/2000/svg" onload="alert(1)"><script>alert(1)</script><foreignObject><iframe src="https://evil.test"></iframe></foreignObject><image href="https://evil.test/pixel"/><a href="https://evil.test"><text>Label</text></a><animate attributeName="href" to="https://evil.test"/><set attributeName="onclick" to="alert(1)"/><text tabindex="1" autofocus="autofocus">Safe label</text></svg>');
  f.mount(); await tick();
  const doc = new JSDOM(f.host.querySelector('iframe').srcdoc).window.document;
  assert.equal(doc.querySelector('svg script, foreignObject, image, a, animate, set, [onload], [tabindex], [autofocus]'), null);
  assert.match(doc.querySelector('svg').textContent, /Safe label/);
  assert.equal(doc.querySelectorAll('script').length, 1);
  assert.equal(doc.querySelector('script').textContent, script.source);
});

test('safe line breaks and hex colors reach the isolated renderer', async () => {
  const source = 'flowchart LR\n A["First<br />Second"]\n classDef change fill:#fff3cd,color:#222\n class A change';
  const f = fixture('```mermaid\n' + source + '\n```');
  f.mount(); await tick();
  assert.match(f.calls[0][1], /First<br\/>Second/);
  assert.match(f.calls[0][1], /classDef change fill:#fff3cd,color:#222/);
});

test('source configuration, resources and arbitrary CSS are rejected before loading', async () => {
  for (const source of [
    '%%{init: {"securityLevel":"loose"}}%%\nflowchart LR\n A-->B',
    '---\nconfig:\n---\nflowchart LR', 'x'.repeat(50001),
    'flowchart LR\n A@{img: "https://tracker.test/pixel"}',
    'flowchart LR\n A["<br onclick=alert(1)>"]',
    'flowchart LR\n A-->B\n classDef a fill:url(https://tracker.test)',
  ]) {
    const f = fixture('```mermaid\n' + source + '\n```');
    f.mount(() => assert.fail('unsupported source reached renderer')); await tick();
    assert.equal(f.host.querySelector('iframe'), null);
    assert.ok(f.host.querySelector('pre code'));
    assert.ok(f.host.querySelector('[role=status]'));
  }
});

test('external CSS/resource references in SVG fall back to source', async () => {
  for (const resource of [
    '<style>@import "https://tracker.test/style.css";</style>',
    '<style>text { fill:url(https://tracker.test/color) }</style>',
    '<rect fill="url(https://tracker.test/color)"/>',
    '<style>text { fill:u\\72l(https://tracker.test/color) }</style>',
    '<style>text { background:image-set("https://tracker.test/image" 1x) }</style>',
  ]) {
    const f = fixture(diagram, async () => `<svg xmlns="http://www.w3.org/2000/svg">${resource}</svg>`);
    f.mount(); await tick();
    assert.equal(f.host.querySelector('iframe'), null);
    assert.ok(f.host.querySelector('pre code'));
  }
});

test('bad diagrams do not block later diagrams; renderer failures preserve original source', async () => {
  let count = 0;
  const f = fixture(diagram + '\n\n' + diagram, async () => { if (++count === 1) throw Error('parse failure'); return svg; });
  f.mount(); await tick();
  assert.equal(f.host.querySelectorAll('iframe').length, 1);
  assert.equal(f.host.querySelectorAll('pre code').length, 1);
  assert.match(f.host.querySelector('[role=status]').textContent, /Diagram unavailable/);
});

test('unmount aborts work, removes frames, and prevents late updates or reopening', async () => {
  const f = fixture();
  const dispose = f.mount(); await tick();
  const preview = f.host.querySelector('[role=button]');
  dispose(); dispose();
  assert.equal(f.host.querySelector('iframe'), null);
  preview.click();
  assert.equal(f.window.document.querySelector('dialog'), null);
  const pending = fixture();
  let resolve;
  const before = pending.host.innerHTML;
  const cancel = pending.mount(() => new Promise(done => { resolve = done; }));
  cancel(); resolve({ render: () => assert.fail('cancelled') }); await tick();
  assert.equal(pending.host.innerHTML, before);
});

test('display failure falls back to original source without creating an image', async () => {
  const f = fixture(); f.mount(); await tick();
  f.host.querySelector('iframe').dispatchEvent(new f.window.Event('error'));
  assert.equal(f.host.querySelector('iframe, img'), null);
  assert.match(f.host.querySelector('pre').textContent, /A\[User\]/);
});

test('aspect ratio and accessible metadata are preserved', async () => {
  const f = fixture(diagram, async () => '<svg xmlns="http://www.w3.org/2000/svg" width="100%" viewBox="-5 -10 180 720"><title>Request flow</title><desc>User sends a request.</desc><text>Flow</text></svg>');
  f.mount(); await tick();
  assert.equal(f.host.querySelector('iframe').title, 'Request flow — User sends a request.');
  assert.equal(f.host.querySelector('[role=button]').style.aspectRatio, '180 / 720');
});


test('diagnostics distinguish failure stages and never log private source, SVG or exception objects', async () => {
  const secret = 'PRIVATE_SOURCE';
  const cases = [
    { source: `flowchart LR\n A["<br onclick=${secret}>"]`, expected: 'unsupported-source' },
    { load: async () => { throw Error(secret); }, expected: 'runtime-load-failed' },
    { render: async () => { throw Error(secret); }, expected: 'renderer-failed' },
    { render: async () => { throw new DiagramFailure('render-timeout'); }, expected: 'render-timeout' },
    { render: async () => `<svg><style>@import "${secret}";</style></svg>`, expected: 'svg-rejected' },
    { load: async () => ({ render: async () => svg, displayScript: null }), expected: 'runtime-invalid' },
  ];
  for (const example of cases) {
    const source = example.source || `flowchart LR\n A["${secret}"]-->B`;
    const f = fixture('```mermaid\n' + source + '\n```', example.render);
    f.mount(example.load); await tick();
    assert.deepEqual(f.warnings, [[`[Mermaid] ${example.expected}`]]);
    assert.doesNotMatch(JSON.stringify(f.warnings), /PRIVATE_SOURCE|<svg|Error:/);
    assert.match(f.host.querySelector('[role=status]').textContent, /Diagram unavailable/);
    assert.ok(f.host.querySelector('pre').textContent.includes(secret)); // Only the local fallback retains source.
  }
});

test('display readiness diagnostics are safe and unmounts do not emit failure warnings', async () => {
  const f = fixture(); f.mount(); await tick();
  f.host.querySelector('iframe').dispatchEvent(new f.window.Event('error'));
  assert.deepEqual(f.warnings, [['[Mermaid] display-load-failed']]);
  const mounted = fixture(); const dispose = mounted.mount(); await tick(); dispose();
  assert.deepEqual(mounted.warnings, []);
});
