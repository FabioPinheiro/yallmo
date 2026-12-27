import { test, expect } from '@playwright/test';

// Synthetic public message snapshots only; unexpected RPCs fail instead of reaching a server/provider.
const id = letter => `sha256:${letter.repeat(64)}`;
const inference = {
  turnId: '00000000-0000-4000-8000-000000000001',
  executionId: '00000000-0000-4000-8000-000000000002',
  providerId: `configured-${'long-id-'.repeat(40)}`,
  model: `<img src=x onerror=alert(1)>${'long-model-'.repeat(30)}`,
  usage: { inputTokens: 24576, cachedInputTokens: 12288, outputTokens: 500,
    cacheWriteTokens: 100, cacheWrite30mTokens: 60, cacheWrite12hTokens: 40,
    reasoningOutputTokens: 120, reportedTotalTokens: 25076 },
};
const messages = [
  { id: id('a'), role: 'user', content: 'Synthetic question' },
  { id: id('b'), parentId: id('a'), role: 'reasoning', content: 'Synthetic public reasoning', inference },
  { id: id('c'), parentId: id('b'), role: 'tool_call', toolName: 'fixture', content: '{}',
    inference: { ...inference, turnId: 'tool-request', providerId: null, usage: null } },
  { id: id('d'), parentId: id('c'), role: 'assistant', content: 'Synthetic partial answer',
    inference: { ...inference, turnId: 'partial-request', usage: { cachedInputTokens: 0, outputTokens: 0 } } },
].map((message, index) => ({ agentId: 'assistant', timestamp: `2026-01-01T00:00:0${index}Z`, blobIds: [], ...message }));
const session = { id: 'debug-fixture', head: id('d'), agentIds: ['assistant'], messageCount: messages.length,
  info: { title: 'Debug fixture' }, revision: 1, meta: { revision: 0 } };

async function setup(page, route) {
  const requests = [];
  await page.setViewportSize({ width: 1200, height: 900 });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    requests.push(request);
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'debug-inference-test',
        identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
        methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
      });
      case 'sessions.list': return reply([session]);
      case 'events.subscribe': return reply({
        subscriptionId: `sub-${request.id}`, streamId: 'test', nonce: request.params.nonce, startSequence: 0,
        messages: request.params.scope.kind === 'inventory' ? [] : messages.map(({ content, ...header }) => header),
        sessions: [session], pending: [], scope: request.params.scope,
      });
      case 'events.unsubscribe': return reply({});
      case 'messages.read': {
        const message = messages.find(value => value.id === request.params.id);
        const { content, ...header } = message;
        return reply({ header, offset: 0, text: content, total: content.length, eof: true });
      }
      default: throw new Error(`Unexpected RPC: ${request.method}`);
    }
  }));
  await page.goto(`/#/${route}`);
  // Exercise individual card disclosures independently of the enclosing compact tool group.
  if (route === 'chat') await page.getByRole('button', { name: 'Compact view', exact: true }).click();
  return requests;
}

async function search(page, query) {
  await page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' }).fill(query);
  await page.locator('.graph-search-results button').first().click();
}

async function expectField(panel, label, value) {
  await expect(panel.locator('dl > div').filter({ has: panel.page().locator('dt', { hasText: new RegExp(`^${label}$`) }) }).locator('dd')).toHaveText(value);
}

async function expectFullMetadata(panel) {
  await expect(panel).toBeVisible();
  await expect(panel.getByText('Inference details', { exact: true })).toBeVisible();
  await expectField(panel, 'Turn ID', inference.turnId);
  await expectField(panel, 'Execution ID', inference.executionId);
  await expectField(panel, 'Configured provider ID', inference.providerId);
  await expectField(panel, 'Model', inference.model);
  for (const [label, value] of Object.entries(inference.usage)) await expectField(panel, label, String(value));
  await expect(panel.locator('img')).toHaveCount(0); // Metadata is escaped text, never HTML.
  expect(await panel.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
}

async function toggleWithoutRequests(page, requests) {
  const before = requests.length;
  await page.locator('.debug-toggle').click();
  expect(requests.length).toBe(before);
}

test('DEBUG exposes turn identity without changing execution identity', async ({ page }) => {
  await setup(page, 'chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Debug fixture' }).click();
  const cards = page.locator('.chat-main .message');
  await expect(cards).toHaveCount(4);
  await page.locator('.debug-toggle').click();
  await cards.nth(1).getByRole('button', { name: 'Expand message', exact: true }).click();
  await expect(cards.nth(1)).toContainText('Synthetic public reasoning');
  const panel = cards.nth(1).locator('.message-debug-inference');
  await expect(panel).toBeVisible();
  await expectField(panel, 'Turn ID', inference.turnId);
  await expectField(panel, 'Execution ID', inference.executionId);
  await expect(panel.locator('dt', { hasText: /^Request ID$/ })).toHaveCount(0);
});

test('Chat reacts to DEBUG, preserves collapse, and distinguishes missing metadata/usage/zero', async ({ page }) => {
  const requests = await setup(page, 'chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Debug fixture' }).click();
  const cards = page.locator('.chat-main .message');
  await expect(cards).toHaveCount(4);
  await expect(cards.nth(3)).toContainText('Synthetic partial answer');
  await expect(page.locator('.message-debug-inference')).toHaveCount(0);
  await toggleWithoutRequests(page, requests);
  await expect(cards.nth(0).locator('.message-debug-identity')).toBeVisible();
  await expect(cards.nth(0).locator('.message-debug-inference')).toHaveCount(0);
  await expect(cards.nth(0).getByText('Inference details', { exact: true })).toHaveCount(0);
  await expect(page.getByText('No inference metadata', { exact: true })).toHaveCount(0);
  await expect(cards.nth(1).locator('.message-debug-inference')).toBeHidden();
  expect(requests.filter(request => request.method === 'messages.read' && request.params.id === id('b'))).toHaveLength(0);
  await cards.nth(1).getByRole('button', { name: 'Expand message', exact: true }).click();
  await expect(cards.nth(1)).toContainText('Synthetic public reasoning');
  await expectFullMetadata(cards.nth(1).locator('.message-debug-inference'));
  const tool = cards.nth(2);
  await expect(tool.locator('.message-debug-inference')).toBeHidden();
  await tool.getByRole('button', { name: 'Expand message', exact: true }).click();
  await expect(tool.locator('.message-body')).toContainText('{}');
  const toolPanel = tool.locator('.message-debug-inference');
  await expectField(toolPanel, 'Configured provider ID', 'Unavailable');
  await expect(toolPanel.locator('dt')).toHaveCount(4);
  const partial = cards.nth(3).locator('.message-debug-inference');
  await expectField(partial, 'inputTokens', 'Unknown');
  await expectField(partial, 'cachedInputTokens', '0');
  await expectField(partial, 'outputTokens', '0');
  await cards.nth(1).getByRole('button', { name: 'Collapse message', exact: true }).click();
  await expect(cards.nth(1).locator('.message-debug-inference')).toBeHidden();
  await toggleWithoutRequests(page, requests);
  await expect(page.locator('.message-debug-inference')).toHaveCount(0);
  await toggleWithoutRequests(page, requests);
  await expect(cards.nth(1).locator('.message-debug-inference')).toBeHidden();
  await cards.nth(1).getByRole('button', { name: 'Expand message', exact: true }).click();
  await expectFullMetadata(cards.nth(1).locator('.message-debug-inference'));
  expect(requests.every(request => ['initialize', 'events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read'].includes(request.method))).toBe(true);
});

test('inference fields keep labels next to values and wrap long metadata at desktop and phone widths', async ({ page }) => {
  await setup(page, 'chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Debug fixture' }).click();
  await page.locator('.debug-toggle').click();
  const card = page.locator('.chat-main .message').nth(1);
  await card.getByRole('button', { name: 'Expand message', exact: true }).click();
  const panel = card.locator('.message-debug-inference');
  await expectFullMetadata(panel);

  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 900 });
    const row = panel.locator('dl > div').filter({ has: page.locator('dt', { hasText: /^outputTokens$/ }) });
    // Read both boxes in one frame: transcript follow-scroll can move between separate browser calls.
    const { label, value } = await row.evaluate(element => {
      const box = selector => {
        const { x, y, width } = element.querySelector(selector).getBoundingClientRect();
        return { x, y, width };
      };
      return { label: box('dt'), value: box('dd') };
    });
    expect(Math.abs(value.y - label.y)).toBeLessThan(2);
    expect(value.x - (label.x + label.width)).toBeGreaterThanOrEqual(0);
    expect(value.x - (label.x + label.width)).toBeLessThan(8);
    expect(await panel.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
    expect(await card.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
  }
});

test('Graph message and session-head inspectors reuse reactive DEBUG details without overflow or requests', async ({ page }) => {
  const requests = await setup(page, 'graph');
  await expect(page.locator('.graph-canvas')).toBeVisible();
  await search(page, id('b'));
  const sidebar = page.locator('.graph-message-sidebar');
  await expect(sidebar.locator('.message')).toContainText('Synthetic public reasoning');
  await expect(sidebar.locator('.message-debug-inference')).toHaveCount(0);
  await toggleWithoutRequests(page, requests);
  await expectFullMetadata(sidebar.locator('.message-debug-inference'));
  await toggleWithoutRequests(page, requests);
  await expect(sidebar.locator('.message-debug-inference')).toHaveCount(0);
  await search(page, 'Debug fixture');
  const headCard = sidebar.locator('.graph-session-message-card .message');
  await expect(headCard).toContainText('Synthetic partial answer');
  await expect(headCard.locator('.message-debug-inference')).toHaveCount(0);
  await toggleWithoutRequests(page, requests);
  await expectField(headCard.locator('.message-debug-inference'), 'outputTokens', '0');
  await expectField(headCard.locator('.message-debug-inference'), 'inputTokens', 'Unknown');
  await toggleWithoutRequests(page, requests);
  await expect(headCard.locator('.message-debug-inference')).toHaveCount(0);
  await search(page, id('b'));
  await toggleWithoutRequests(page, requests);
  await expectFullMetadata(sidebar.locator('.message-debug-inference'));
  expect(await sidebar.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
});
