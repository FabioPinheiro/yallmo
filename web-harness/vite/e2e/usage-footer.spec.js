import { test, expect } from '@playwright/test';

// Synthetic public headers only. No live server, providers, new RPCs or token estimation.
const id = letter => `sha256:${letter.repeat(64)}`;
const inference = {
  turnId: 'measured', executionId: 'execution', providerId: 'configured', model: 'fixture-model',
  usage: { inputTokens: 24576, cachedInputTokens: 12288, outputTokens: 500 },
};
const root = { id: id('a'), agentId: 'user', timestamp: '2026-01-01T00:00:00Z', role: 'user', blobIds: [] };
const owner = { ...root, id: id('b'), parentId: root.id, role: 'reasoning', inference };
const sibling = { ...root, id: id('c'), parentId: owner.id, role: 'assistant' };

async function setup(page, model = 'fixture-model') {
  const requests = [], subscriptions = new Map();
  const messages = [root, { ...owner, inference: { ...inference, model } }, sibling];
  let main = { id: 'main', head: sibling.id, agentIds: ['assistant'], messageCount: 3,
    revision: 1, info: { title: 'Main' } };
  const empty = { id: 'empty', agentIds: ['assistant'], messageCount: 0, revision: 1, info: { title: 'Empty' } };
  let send;
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => {
    send = ws.send.bind(ws);
    ws.onMessage(raw => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
      switch (request.method) {
        case 'initialize': return reply({
          serverInstanceId: 'usage-footer-test', identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
          methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read'],
          notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
        });
        case 'sessions.list': return reply([main, empty]);
        case 'events.subscribe': {
          const { scope, nonce } = request.params;
          const subscriptionId = `sub-${request.id}`;
          subscriptions.set(subscriptionId, { scope, nonce, sequence: 0 });
          return reply({ subscriptionId, streamId: 'test', nonce, startSequence: 0,
            messages: scope.kind === 'session' && scope.sessionId === 'main' ? messages : [],
            sessions: scope.kind === 'session' ? [scope.sessionId === 'main' ? main : empty] : [main, empty],
            pending: [], scope });
        }
        case 'events.unsubscribe': subscriptions.delete(request.params.subscriptionId); return reply({});
        case 'messages.read': {
          const header = messages.find(message => message.id === request.params.id);
          if (!header) throw new Error(`Unknown message ${request.params.id}`);
          return reply({ header, offset: 0, text: '', total: 0, eof: true });
        }
        default: throw new Error(`Unexpected RPC ${request.method}`);
      }
    });
  });
  await page.goto('/#/chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Main' }).click();
  const footer = page.locator('.chat-main .usage-footer');
  await expect(footer).toContainText('1 recorded requests');
  return {
    requests, footer,
    publish(message, confirmed = false, replay = false) {
      if (confirmed) {
        messages.push(message);
        main = { ...main, head: message.id, messageCount: messages.length, revision: main.revision + 1 };
      }
      for (const [subscriptionId, subscription] of subscriptions) {
        if (subscription.scope.kind !== 'session' || subscription.scope.sessionId !== 'main') continue;
        if (!replay) subscription.sequence++;
        send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
          subscriptionId, streamId: 'test', nonce: subscription.nonce, sequence: subscription.sequence,
          origin: { sessionId: 'main' },
          change: { kind: confirmed ? 'confirmed' : 'pending', operationId: 'turn', messages: [message],
            ...(confirmed ? { sessions: [main] } : {}) },
        } }));
      }
    },
  };
}

const metric = (footer, label) => footer.locator('.usage-metric').filter({ hasText: label });

test('compact footer stays visible while DEBUG gates the detailed legend without requests', async ({ page }) => {
  const { footer, requests } = await setup(page);
  await expect(metric(footer, '↑ Uncached incl. writes')).toHaveText('↑ Uncached incl. writes 12.3k');
  await expect(metric(footer, '↓ Output')).toHaveText('↓ Output 500');
  await expect(metric(footer, 'R Read')).toHaveText('R Read 12.3k');
  await expect(metric(footer, 'Last CH')).toHaveText('Last CH 50.0%');
  await expect(metric(footer, 'Avg CH')).toHaveText('Avg CH 50.0%');
  await expect(metric(footer, 'Context')).toHaveText('Context 25.1k tokens');
  await expect(footer).toContainText('Last model: fixture-model');
  await expect(page.locator('.message-debug-inference')).toHaveCount(0);
  expect(requests.filter(request => request.method === 'messages.read' && request.params.id === owner.id)).toHaveLength(0);
  await expect(footer.locator('details')).toBeHidden();
  await expect(footer.locator('summary')).toBeHidden();
  await expect(footer.locator('dl')).toBeHidden();
  const before = requests.length;
  await page.locator('.debug-toggle').click();
  await expect(footer.locator('summary')).toBeVisible();
  await footer.locator('summary').focus();
  await page.keyboard.press('Enter');
  await expect(footer.locator('dl')).toBeVisible();
  await expect(footer.locator('dl')).toContainText('12288 tokens; 1/1 recorded requests');
  await expect(footer).toContainText('Not session-lifetime spending or a complete bill');
  await page.locator('.debug-toggle').click();
  await expect(footer.locator('details')).toBeHidden();
  await expect(footer.locator('summary')).toBeHidden();
  await expect(footer.locator('dl')).toBeHidden();
  await expect(metric(footer, 'Last CH')).toBeVisible();
  await expect(footer.locator('.usage-model')).toBeVisible();
  await page.locator('.debug-toggle').click();
  await expect(footer.locator('dl')).toBeVisible();
  expect(requests.length).toBe(before);
  expect(requests.every(request => ['initialize', 'events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read'].includes(request.method))).toBe(true);
});

test('context follows the last model while Avg CH weights input across turns', async ({ page }) => {
  const { footer, publish } = await setup(page, 'gpt-6.1-sol');
  await expect(metric(footer, 'Context')).toHaveText('Context 5.0%/500k');
  publish({ ...root, id: id('d'), parentId: sibling.id, role: 'assistant', timestamp: '2026-01-01T00:00:01Z',
    inference: { ...inference, turnId: 'astra', model: 'gpt-6.3-astra',
      usage: { inputTokens: 15000, cachedInputTokens: 0, outputTokens: 776 } } });
  await expect(metric(footer, 'Context')).toHaveText('Context 5.8%/272k');
  await expect(metric(footer, 'Last CH')).toHaveText('Last CH 0.0%');
  await expect(metric(footer, 'Avg CH')).toHaveText('Avg CH 31.0%');
  await page.locator('.debug-toggle').click();
  await footer.locator('summary').click();
  await expect(footer.locator('dl')).toContainText('15776 tokens (input + output); 272000 token window');
});

test('pending, confirmation and replay do not double count; unreported latest usage clears CH', async ({ page }) => {
  const { footer, publish } = await setup(page);
  const unknown = { ...root, id: id('d'), parentId: sibling.id, role: 'reasoning',
    timestamp: '2026-01-01T00:00:01Z', inference: { ...inference, turnId: 'unknown', usage: null } };
  publish(unknown);
  await expect(footer).toContainText('2 recorded requests');
  await expect(metric(footer, 'Last CH')).toHaveText('Last CH N/A');
  await expect(metric(footer, 'Avg CH')).toHaveText('Avg CH 50.0% (partial)');
  await expect(metric(footer, 'Context')).toHaveText('Context N/A');
  await expect(metric(footer, '↓ Output')).toHaveText('↓ Output 500 (partial)');
  publish(unknown, true);
  await expect(page.locator('.chat-main .message')).toHaveCount(4);
  await expect(footer).toContainText('2 recorded requests');
  publish(unknown, false, true);
  await expect(footer).toContainText('2 recorded requests');
  const zero = { ...unknown, id: id('e'), parentId: unknown.id, timestamp: '2026-01-01T00:00:02Z',
    inference: { ...inference, turnId: 'zero', usage: { inputTokens: 100, cachedInputTokens: 0, outputTokens: 0 } } };
  publish(zero);
  await expect(footer).toContainText('3 recorded requests');
  await expect(metric(footer, 'Last CH')).toHaveText('Last CH 0.0%');
  await page.locator('.conversation-list button').filter({ hasText: 'Empty' }).click();
  await expect(footer).toContainText('0 recorded requests');
  await expect(metric(footer, 'Last CH')).toHaveText('Last CH N/A');
  await expect(metric(footer, 'Avg CH')).toHaveText('Avg CH N/A');
  await expect(metric(footer, 'Context')).toHaveText('Context N/A');
  await expect(metric(footer, '↓ Output')).toHaveText('↓ Output N/A');
  await expect(footer.locator('.usage-model')).toBeEmpty();
  await page.locator('.conversation-list button').filter({ hasText: 'Main' }).click();
  await expect(footer).toContainText('2 recorded requests'); // Pending work is not fabricated after resubscription.
  await expect(metric(footer, 'Last CH')).toHaveText('Last CH N/A');
});

test('footer wraps long escaped metadata at desktop, phone and enlarged text sizes', async ({ page }) => {
  const { footer } = await setup(page, `<img src=x onerror=alert(1)>${'long-model-'.repeat(30)}`);
  await expect(footer.locator('img')).toHaveCount(0);
  await page.locator('.debug-toggle').click();
  await footer.locator('summary').click();
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 900 });
    if (width === 390) {
      await expect(footer).toBeHidden();
      await page.getByRole('button', { name: 'Token usage' }).click();
    }
    await expect(metric(footer, 'Last CH')).toBeVisible();
    expect(await footer.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  }
  await page.evaluate(() => { document.documentElement.style.fontSize = '200%'; });
  expect(await footer.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
});
