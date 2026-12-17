import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mermaidRendererPlugin } from './mermaid-renderer-plugin.js';

test('client runtimes have exact CSP hashes; no HTML endpoints or image assets', async () => {
  const plugin = mermaidRendererPlugin();
  const id = plugin.resolveId('virtual:mermaid-frame-scripts');
  const source = await plugin.load(id);
  const scripts = JSON.parse(source.slice('export default '.length, -1));
  assert.deepEqual(Object.keys(scripts), ['render', 'display']);
  for (const runtime of Object.values(scripts)) {
    assert.equal(runtime.hash, 'sha256-' + createHash('sha256').update(runtime.source).digest('base64'));
    assert.doesNotMatch(runtime.source, /<\/script/i);
  }
  const assets = [];
  await plugin.generateBundle.call({ emitFile(asset) { assets.push(asset); } });
  assert.equal(assets.length, 1);
  assert.equal(assets[0].fileName, 'diagram-script-hashes.txt');
  for (const runtime of Object.values(scripts)) assert.ok(assets[0].source.includes(runtime.hash));
  const tags = await plugin.transformIndexHtml();
  for (const runtime of Object.values(scripts)) assert.ok(tags[0].attrs.content.includes(`'${runtime.hash}'`));
});
