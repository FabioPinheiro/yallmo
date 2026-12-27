import { test, expect } from '@playwright/test';
import { openSettings } from './settings-helpers.js';

// Header-only subscriptions deliberately carry no ownership or recovery information.
const id = i => `sha256:${String(i).padStart(64, '0')}`;
const messages = ['user', 'tool_call', 'tool_result', 'workspace_changed', 'tool_call', 'assistant', 'user', 'workspace_changed']
  .map((role, i) => ({ id: id(i), ...(i ? { parentId: id(i - 1) } : {}), role,
    timestamp: `2026-01-01T00:00:0${i}Z`, agentId: role === 'user' ? 'user-test' : 'assistant', blobIds: [] }));
const missing = [{ messageId: id(4), callId: 'missing', name: 'bash' }];
const rewind = { kind: 'rewind', observedHead: id(7), targetHead: id(3), visibleMessage: id(2), excludedCount: 4, missing };
const button = (page, name) => page.getByRole('button', { name, exact: true });

async function setup(page, route, kind = 'rewind', outcome = 'ok') {
  const requests = [];
  let count = messages.length, revision = 1;
  const session = () => ({ id: 'broken', head: id(count - 1), messageCount: count, agentIds: ['assistant'],
    info: { title: 'Broken session' }, revision, canContinue: count === 4 });
  const fixture = { kind, point: rewind, calls: method => requests.filter(r => r.method === method) };
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => {
    ws.onMessage(raw => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
      switch (request.method) {
        case 'initialize': return reply({ serverInstanceId: 'recovery-test',
          identity: { id: 'test', role: 'operator', agentIds: ['user-test', 'web-user-test'] },
          methods: ['turn.submit', 'turn.generate', 'events.subscribe', 'events.unsubscribe', 'sessions.list',
            'sessions.state', 'sessions.moveHead', 'messages.read'], notifications: ['events.update'],
          maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'], defaultAgentId: 'assistant' });
        case 'sessions.list': return reply([session()]);
        case 'events.subscribe': {
          const { scope, nonce } = request.params;
          const subscriptionId = `sub-${requests.length}`;
          const selected = scope.sessionId === 'broken';
          if (selected) fixture.advance = () => {
            count = 4; revision++;
            ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
              subscriptionId, nonce, streamId: 'test', sequence: 1,
              change: { kind: 'confirmed', operationId: 'external', messages: [], sessions: [session()] },
            } }));
          };
          return reply({ subscriptionId, streamId: 'test', nonce, startSequence: 0,
            messages: scope.kind === 'all' ? messages : selected ? messages.slice(0, count) : [],
            sessions: scope.kind !== 'session' || selected ? [session()] : [], pending: [], scope });
        }
        case 'events.unsubscribe': return reply({});
        case 'messages.read': {
          const header = messages.find(m => m.id === request.params.id);
          const text = header.id === id(6) ? 'Later user prompt' : header.id === id(2) ? 'Completed result' : header.role;
          return reply({ header, offset: 0, text, total: text.length, eof: true });
        }
        case 'sessions.state': {
          const toolRecovery = fixture.kind === 'rewind' ? fixture.point : { kind: fixture.kind, observedHead: id(7), missing };
          return reply({ ...session(), ...(count === 8 ? { toolRecovery } : {}) });
        }
        case 'sessions.moveHead':
          if (outcome === 'conflict') return ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id,
            error: { code: -32001, message: 'Conflict' } }));
          count = 4; revision++;
          if (outcome === 'disconnect') return ws.close({ code: 1011, reason: 'reply lost' });
          return reply(session());
        case 'turn.generate': case 'turn.submit': return; // Capture only. No provider or tool is contacted.
        default: throw new Error(`Unexpected RPC ${request.method}`);
      }
    });
  });
  await page.goto(`/#/${route}`);
  await selectBroken(page, route);
  return fixture;
}

async function selectBroken(page, route) {
  if (route === 'graph') {
    await openSettings(page);
    await page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' }).fill('broken');
    await page.locator('.graph-search-results button').first().click();
  } else await page.locator('.conversation-list button').filter({ hasText: 'Broken session' }).click();
}

for (const route of ['chat', 'graph']) test(`${route}: review a hidden target, cancel, rewind once, pause and explicitly Continue`, async ({ page }) => {
  const { calls } = await setup(page, route);
  const draft = page.locator(`#${route}-composer`);
  await draft.fill('Keep this draft');
  await expect(page.getByText('No result recorded — command may have run', { exact: true })).toBeVisible();
  await draft.press('Enter');
  await expect(draft).toHaveValue('Keep this draft');
  if (route === 'chat') await expect(page.locator('.message-group').first()).not.toHaveAttribute('open');
  const recover = button(page.locator('article.message'), 'Recover from here…');
  await expect(recover).toBeVisible();
  expect(calls('sessions.moveHead')).toHaveLength(0);
  const dialog = page.getByRole('dialog', { name: 'Move conversation back?' });
  await recover.click();
  await expect(button(dialog, 'Cancel')).toBeFocused();
  await expect(dialog).toContainText('Completed result');
  await expect(dialog).toContainText('Later user prompt');
  await expect(dialog).toContainText('Hidden workspace record');
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await recover.click();
  await button(dialog, 'Cancel').click();
  await expect(dialog).toHaveCount(0);
  expect(calls('sessions.moveHead')).toHaveLength(0);
  await recover.click();
  await button(dialog, 'Move back').evaluate(b => { b.click(); b.click(); });
  await expect(page.locator('.toast-info').filter({ hasText: 'Conversation moved back' })).toBeVisible();
  await expect(page.locator('.composer')).not.toContainText('Conversation moved back');
  await expect(draft).toHaveValue('Keep this draft');
  expect(calls('sessions.moveHead').map(r => r.params)).toEqual([
    { sessionId: 'broken', expectedHead: id(7), head: id(3), confirmRecovery: true }]);
  expect(calls('turn.submit')).toHaveLength(0);
  expect(calls('turn.generate')).toHaveLength(0);
  if (route === 'chat') await page.getByRole('button', { name: /Continue from saved history for message/ }).click();
  else await button(page, 'Continue').click();
  await button(page.getByRole('dialog'), 'Continue').click();
  await expect.poll(() => calls('turn.generate').length).toBe(1);
  expect(calls('turn.generate')[0].params).toMatchObject({ source: 'broken', expectedHead: id(3), mode: { kind: 'continue' } });
});

for (const outcome of ['conflict', 'disconnect']) test(`chat: refresh and never replay after ${outcome}`, async ({ page }) => {
  const { calls } = await setup(page, 'chat', 'rewind', outcome);
  await page.locator('#chat-composer').fill('Still here');
  await button(page, 'Recover from here…').click();
  await button(page, 'Move back').click();
  if (outcome === 'conflict') {
    await expect(page.locator('.chat-notice')).toContainText('Move not confirmed');
    await expect(page.locator('.toast-info').filter({ hasText: 'Conversation moved back' })).toHaveCount(0);
  } else {
    await expect(page.locator('.toast-info').filter({ hasText: 'Conversation moved back' })).toBeVisible();
    await expect(page.locator('.chat-notice')).toBeHidden();
  }
  await expect(page.locator('#chat-composer')).toHaveValue('Still here');
  await expect.poll(() => calls('sessions.state').length).toBeGreaterThan(1);
  expect(calls('sessions.moveHead')).toHaveLength(1);
  expect(calls('turn.generate')).toHaveLength(0);
});

for (const route of ['chat', 'graph']) test(`${route}: reload a prompt target and invalidate an open review when the head changes`, async ({ page }) => {
  const fixture = await setup(page, route);
  fixture.point = { ...rewind, visibleMessage: id(0), targetHead: id(0), excludedCount: 7 };
  await page.reload();
  await selectBroken(page, route);
  await button(page.locator('.message-user'), 'Recover from here…').click();
  await expect(page.getByRole('dialog')).toBeVisible();
  fixture.advance();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(button(page, 'Recover from here…')).toHaveCount(0);
  expect(fixture.calls('sessions.moveHead')).toHaveLength(0);
});

test('active ownership ends without a publication, reload rechecks blocked paths', async ({ page }) => {
  const fixture = await setup(page, 'chat', 'active');
  await expect.poll(() => fixture.calls('sessions.state').length).toBe(1);
  await expect(button(page, 'Recover from here…')).toHaveCount(0);
  fixture.kind = 'rewind';
  await button(page, 'Recover from here…').click();
  fixture.kind = 'invalid';
  await page.reload();
  await selectBroken(page, 'chat');
  await expect.poll(() => fixture.calls('sessions.state').length).toBeGreaterThanOrEqual(3);
  await page.locator('#chat-composer').fill('Blocked draft');
  await expect(button(page, 'Send')).toBeDisabled();
  await expect(button(page, 'Recover from here…')).toHaveCount(0);
  fixture.kind = 'noPoint';
  await page.reload();
  await selectBroken(page, 'chat');
  await expect(page.locator('.tool-missing')).toBeVisible();
  await expect(button(page, 'Recover from here…')).toHaveCount(0);
  expect(fixture.calls('sessions.moveHead')).toHaveLength(0);
});
