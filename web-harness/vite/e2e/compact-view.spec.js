import { test, expect } from '@playwright/test';

// Synthetic headers and events only; never accesses a provider or real conversation.
const id = index => `sha256:${index.toString(16).padStart(64, '0')}`;
const message = (index, role) => ({
  id: id(index), ...(index ? { parentId: id(index - 1) } : {}), agentId: 'assistant',
  timestamp: '2026-01-01T00:00:00Z', role, blobIds: [],
});
async function setup(page) {
  const messages = ['user', 'reasoning', 'tool_call', 'tool_result', 'assistant', 'user', 'reasoning']
    .map((role, index) => message(index, role));
  const requests = [], subscriptions = new Map();
  let send;
  let session = { id: 'compact', head: messages.at(-1).id, agentIds: ['assistant'], messageCount: messages.length,
    revision: 1, info: { title: 'Compact fixture' } };
  await page.setViewportSize({ width: 1200, height: 900 });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => {
    send = ws.send.bind(ws);
    ws.onMessage(raw => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
      switch (request.method) {
        case 'initialize': return reply({
          serverInstanceId: 'compact-test', identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
          methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read'],
          notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
        });
        case 'sessions.list': return reply([session]);
        case 'events.subscribe': {
          const { scope, nonce } = request.params;
          const subscriptionId = `sub-${request.id}`;
          subscriptions.set(subscriptionId, { scope, nonce, sequence: 0 });
          return reply({ subscriptionId, streamId: 'test', nonce, startSequence: 0,
            messages: scope.kind === 'session' && scope.sessionId === session.id ? messages : [],
            sessions: [session], pending: [], scope });
        }
        case 'events.unsubscribe': subscriptions.delete(request.params.subscriptionId); return reply({});
        case 'messages.read': {
          const header = messages.find(value => value.id === request.params.id);
          return reply({ header, offset: 0, text: '', total: 0, eof: true });
        }
        default: throw new Error(`Unexpected RPC ${request.method}`);
      }
    });
  });
  await page.goto('/#/chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Compact fixture' }).click();
  await expect(page.locator('.chat-main article.message')).toHaveCount(7);
  return {
    requests,
    append(role, confirmed = false) {
      const next = message(messages.length, role);
      messages.push(next);
      session = { ...session, head: next.id, messageCount: messages.length, revision: session.revision + 1 };
      for (const [subscriptionId, subscription] of subscriptions) {
        if (subscription.scope.kind !== 'session' || subscription.scope.sessionId !== session.id) continue;
        send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
          subscriptionId, streamId: 'test', nonce: subscription.nonce, sequence: ++subscription.sequence,
          origin: { sessionId: session.id }, change: {
            kind: confirmed ? 'confirmed' : 'pending', operationId: 'turn',
            messages: confirmed ? messages : messages.slice(7), ...(confirmed ? { sessions: [session] } : {}),
          },
        } }));
      }
    },
  };
}

test('Jump to latest message preserves the reading position until activated, then resumes following', async ({ page }) => {
  const { append } = await setup(page);
  const history = page.locator('.chat-history');
  const jump = page.getByRole('button', { name: 'Jump to latest message' });
  const distance = () => history.evaluate(el => el.scrollHeight - el.scrollTop - el.clientHeight);
  const messages = history.locator('article.message');
  await expect(jump).toBeHidden();
  for (let i = 0; i < 16; i++) append('assistant');
  await expect(messages).toHaveCount(23);
  await expect.poll(distance).toBeLessThan(1);
  await history.evaluate(el => { el.scrollTop -= 120; });
  await expect(jump).toBeVisible();
  await history.evaluate(el => { el.scrollTop += 60; });
  await expect(jump).toBeHidden();
  await history.evaluate(el => { el.scrollTop = 50; });
  await expect(jump).toBeVisible();
  append('assistant');
  await expect(messages).toHaveCount(24);
  await expect(jump).toBeVisible();
  expect(await history.evaluate(el => el.scrollTop)).toBe(50);
  await jump.click();
  await expect(jump).toBeHidden();
  await expect(history).toBeFocused();
  await expect.poll(distance).toBeLessThan(1);
  append('assistant');
  await expect(messages).toHaveCount(25);
  await expect.poll(distance).toBeLessThan(1);
  await expect(jump).toBeHidden();

  await page.setViewportSize({ width: 390, height: 640 });
  await history.evaluate(el => { el.scrollTop = 0; });
  await expect(jump).toBeInViewport();
  const box = await jump.boundingBox();
  expect(box.y + box.height).toBeLessThan((await page.locator('.composer').boundingBox()).y);
  const grip = page.locator('.composer-grip');
  await grip.click();
  expect(await history.evaluate(el => el.scrollTop)).toBe(0);
  await jump.press('Enter');
  await expect.poll(distance).toBeLessThan(1);
  await grip.click();
  await grip.click();
  await expect.poll(distance).toBeLessThan(1);
  await expect(jump).toBeHidden();
});

test('Compact view starts enabled, supports keyboard disclosure and full view, and resets on reload', async ({ page }) => {
  const { requests } = await setup(page);
  const toggle = page.getByRole('button', { name: 'Compact view', exact: true });
  await expect(toggle).toHaveAttribute('aria-pressed', 'true');
  await expect(page.getByRole('heading', { name: 'Playback', exact: true })).toHaveCount(0);
  await expect(page.locator('#auto-read')).toBeVisible();
  const before = requests.length;
  const groups = page.locator('.message-group');
  await expect(groups).toHaveCount(2);
  await expect(groups.first().locator('summary')).toHaveText('3 intermediate messages');
  await expect(groups.first()).not.toHaveAttribute('open');
  await expect(groups.last()).toHaveAttribute('open');
  await expect(page.locator('.chat-main article.message:visible')).toHaveCount(4);
  await groups.first().locator('summary').focus();
  await page.keyboard.press('Enter');
  await expect(groups.first()).toHaveAttribute('open');
  await expect(page.locator('.chat-main article.message:visible')).toHaveCount(7);
  await page.keyboard.press('Space');
  await expect(groups.first()).not.toHaveAttribute('open');
  expect(requests.length).toBe(before); // Grouping never fetches bodies or modifies history.
  await toggle.click();
  await expect(toggle).toHaveAttribute('aria-pressed', 'false');
  await expect(groups).toHaveCount(0);
  await expect(page.locator('.chat-main article.message:visible')).toHaveCount(7);
  await page.reload();
  await expect(toggle).toHaveAttribute('aria-pressed', 'true');
});

test('latest group grows without resetting manual toggles, then collapses on a newer assistant response', async ({ page }) => {
  const { append } = await setup(page);
  const latest = page.locator('.message-group').last();
  await expect(latest).toHaveAttribute('open');
  await latest.locator('summary').click();
  await expect(latest).not.toHaveAttribute('open');
  append('tool_call');
  await expect(latest.locator('summary')).toHaveText('2 intermediate messages');
  await expect(latest).not.toHaveAttribute('open');
  await latest.locator('summary').click();
  append('tool_result');
  await expect(latest.locator('summary')).toHaveText('3 intermediate messages');
  await expect(latest).toHaveAttribute('open');
  // Focus within the group returns to its summary when the response auto-collapses it.
  await latest.locator('article').first().getByRole('button', { name: 'Raw', exact: true }).focus();
  append('assistant', true);
  await expect(latest).not.toHaveAttribute('open');
  await expect(latest.locator('summary')).toBeFocused();
  await expect(page.locator('.chat-main article.message-assistant:visible')).toHaveCount(2);
  await latest.locator('summary').click();
  await expect(latest).toHaveAttribute('open');
  await expect(latest.locator('article.message:visible')).toHaveCount(3);
  await page.setViewportSize({ width: 390, height: 844 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});
