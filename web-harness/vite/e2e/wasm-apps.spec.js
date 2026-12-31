import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';

// Only the transport is synthetic. The optional switches test uses the real pinned UI build.
const id = n => `sha256:${String(n).padStart(64, '0')}`;
const blob = n => `00000000-0000-4000-8000-00000000000${n}`;
const button = (page, name) => page.getByRole('button', { name, exact: true });

async function installViewer(page, bytes) {
  const requests = [];
  const messages = [];
  const bodies = new Map();
  function add(n, parent, role, text, fields = {}) {
    messages.push({ id: id(n), ...(parent ? { parentId: id(parent) } : {}), agentId: 'assistant',
      timestamp: `2026-01-01T00:00:0${n}Z`, role, blobIds: [], ...fields });
    bodies.set(id(n), text);
  }
  add(1, 0, 'user', 'Create an interactive app');
  for (const n of [2, 5]) {
    const tool = { toolName: 'bloodcode', toolCallId: `call-${n}` };
    add(n, 1, 'tool_call', JSON.stringify({ code: `// revision ${n}\nnamespace preview` }), tool);
    add(n + 1, n, 'tool_result', 'Build complete', { ...tool, blobIds: [blob(n)], artifact: {
      name: 'Preferences', producer: 'blood', runtime: 'blood-ui-v1', entryPoint: 'surface.wasm',
      files: [{ name: 'surface.wasm', mediaType: 'application/wasm', size: bytes.length, blobId: blob(n) }],
    } });
    add(n + 2, n + 1, 'assistant', 'Ready');
  }
  const session = { id: 'preferences', head: id(7), agentIds: ['assistant'], messageCount: 4,
    info: { title: 'Switches demo' }, revision: 1 };
  const ancestry = head => {
    const result = [];
    while (head) {
      const message = messages.find(item => item.id === head);
      if (!message) throw Error(`Missing header: ${head}`);
      result.unshift(message);
      head = message.parentId;
    }
    return result;
  };
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const { id, method, params } = JSON.parse(String(raw));
    requests.push({ method, params });
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id, result }));
    switch (method) {
      case 'initialize': return reply({ serverInstanceId: 'wasm-test',
        identity: { id: 'test', role: 'viewer', agentIds: [] }, configuredAgentIds: ['assistant'],
        methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read', 'messages.ancestors', 'blobs.read'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384 });
      case 'sessions.list': return reply([session]);
      case 'events.subscribe': return reply({ subscriptionId: `sub-${id}`, streamId: 'test', nonce: params.nonce,
        startSequence: 0, scope: params.scope, pending: [], sessions: [session],
        messages: params.scope.kind === 'all' ? messages : params.scope.kind === 'session' ? ancestry(session.head) : [] });
      case 'events.unsubscribe': return reply({});
      case 'messages.ancestors': return reply({ messages: ancestry(params.head) });
      case 'messages.read': {
        const header = messages.find(m => m.id === params.id);
        const text = bodies.get(params.id);
        return reply({ header, offset: 0, text, total: text.length, eof: true });
      }
      case 'blobs.read': {
        const { blobId, offset, maxBytes } = params;
        const chunk = bytes.subarray(offset, offset + Math.min(maxBytes, 16384));
        return reply({ blobId, offset, totalBytes: bytes.length, eof: offset + chunk.length === bytes.length,
          dataBase64: chunk.toString('base64') });
      }
      default: throw new Error(`Unexpected RPC: ${method}`);
    }
  }));
  await page.setViewportSize({ width: 1280, height: 900 });
  return { requests, reads: () => requests.filter(r => r.method === 'blobs.read').map(r => r.params) };
}

test('viewer opens the exact Chat build; deep links on another branch do not auto-run', async ({ page }) => {
  const { reads } = await installViewer(page, Buffer.alloc(17000));
  await page.goto('/#/chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Switches demo' }).click();
  const card = page.getByText('Open application', { exact: true }).first();
  await expect(card).toBeVisible(); // Even with compact Chat enabled.
  await card.click();
  await expect(page).toHaveURL(url => url.hash === `#/wasm/${id(6)}`);
  await expect(button(page, 'Run')).toBeEnabled();
  await button(page, 'Source').click();
  await expect(page.getByText(/revision 5/)).toBeVisible();
  await page.getByText('← All WASM Apps').click();
  const builds = page.locator('a.wasm-card');
  await expect(builds).toHaveCount(2);
  await expect(builds.first()).toHaveAttribute('href', `#/wasm/${id(6)}`);
  await expect(builds.last()).toHaveAttribute('href', `#/wasm/${id(3)}`);
  await builds.last().click();
  await expect(page).toHaveURL(url => url.hash === `#/wasm/${id(3)}`);
  await page.reload();
  await expect(button(page, 'Run')).toBeEnabled();
  await button(page, 'Source').click();
  await expect(page.getByText(/revision 2/)).toBeVisible();
  expect(reads()).toEqual([]);
  await button(page, 'Preview').click();
  await button(page, 'Run').click();
  await expect.poll(() => reads().map(r => [r.blobId, r.offset])).toEqual([[blob(2), 0], [blob(2), 16384]]);
  await expect(button(page, 'Run')).toBeEnabled(); // Invalid Wasm must not leave the viewer running.
});

test('a viewer can interact with the real switches app locally and stop it', async ({ page }) => {
  test.skip(!process.env.YALLMO_SWITCHES_WASM, 'Set YALLMO_SWITCHES_WASM to a compiled switches module');
  const { requests } = await installViewer(page, readFileSync(process.env.YALLMO_SWITCHES_WASM));
  await page.goto(`/#/wasm/${id(6)}`);
  await button(page, 'Run').click();
  const toggle = page.getByRole('switch', { name: 'Clean up speech' });
  await expect(toggle).toBeChecked();
  const before = requests.length;
  await toggle.focus();
  await page.keyboard.press('r');
  await expect(toggle).toBeFocused();
  await page.keyboard.press('Space');
  await expect(toggle).not.toBeChecked();
  expect(requests).toHaveLength(before);
  await button(page, 'Restart').click();
  await expect(toggle).toBeChecked();
  expect(requests).toHaveLength(before);
  await button(page, 'Stop').click();
  await expect(toggle).toHaveCount(0);
  await button(page, 'Run').click();
  await expect(toggle).toBeChecked();
  await page.goto('/#/chat');
  await expect(toggle).toHaveCount(0);
});
