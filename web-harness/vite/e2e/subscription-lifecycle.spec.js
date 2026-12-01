import { test, expect } from '@playwright/test';

// Audit the actual SPA's subscription ownership without accessing providers or user conversations.
test('Chat and Graph keep only their intended subscriptions across navigation and reconnect', async ({ page }) => {
  const connections = [];
  const requests = [];
  let checks = 0;
  await page.route('**/auth/session', route => ++checks === 1
    ? route.fulfill({ json: { username: 'test' } }) : route.abort('failed'));
  await page.routeWebSocket('**/rpc', ws => {
    const connection = { ws, active: new Map(), subscriptions: [], closed: false };
    connections.push(connection);
    ws.onClose(() => { connection.closed = true; connection.active.clear(); });
    ws.onMessage(raw => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
      switch (request.method) {
        case 'initialize': return reply({
          serverInstanceId: 'subscription-audit',
          identity: { id: 'test', role: 'operator', agentIds: ['user-test', 'web-user-test'] },
          methods: ['turn.submit', 'events.subscribe', 'events.unsubscribe'],
          notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
        });
        case 'events.subscribe': {
          const { nonce, scope } = request.params;
          const id = `subscription-${connections.length}-${connection.subscriptions.length}`;
          connection.active.set(id, scope);
          connection.subscriptions.push({ id, nonce, scope });
          return reply({
            subscriptionId: id, streamId: 'audit-stream', nonce, startSequence: 0,
            messages: [], sessions: [], pending: [], scope, historyDeferred: false,
          });
        }
        case 'events.unsubscribe': connection.active.delete(request.params.subscriptionId); return reply({});
        case 'messages.list': return reply([]);
        default: throw new Error(`Unexpected RPC during subscription audit: ${request.method}`);
      }
    });
  });
  const activeScopes = () => connections.filter(connection => !connection.closed)
    .flatMap(connection => [...connection.active.values()].map(scope => scope.kind)).sort();
  await page.goto('/');
  await expect.poll(activeScopes).toEqual(['inventory', 'session']);
  await expect(page.locator('#chat-composer')).toBeVisible();
  expect(connections[0].subscriptions).toHaveLength(2);

  // Selecting the already mounted route must not add another pair of feeds.
  await page.getByRole('link', { name: 'Chat', exact: true }).click();
  await expect.poll(activeScopes).toEqual(['inventory', 'session']);
  expect(connections[0].subscriptions).toHaveLength(2);

  for (let cycle = 0; cycle < 3; cycle++) {
    await page.getByRole('link', { name: 'Conversation graph', exact: true }).click();
    await expect.poll(activeScopes).toEqual(['all']);
    await page.getByRole('link', { name: 'Chat', exact: true }).click();
    await expect.poll(activeScopes).toEqual(['inventory', 'session']);
  }
  await page.getByRole('link', { name: 'All messages', exact: true }).click();
  await expect.poll(activeScopes).toEqual([]);
  await page.getByRole('link', { name: 'Chat', exact: true }).click();
  await expect.poll(activeScopes).toEqual(['inventory', 'session']);

  const previous = connections.at(-1);
  previous.closed = true;
  previous.active.clear();
  previous.ws.close({ code: 1013, reason: 'Synthetic subscription audit reconnect' });
  await expect.poll(() => connections.length).toBe(2);
  await expect.poll(activeScopes).toEqual(['inventory', 'session']);
  expect(connections[0].closed).toBe(true);
  expect(connections[1].subscriptions.map(subscription => subscription.scope.kind).sort())
    .toEqual(['inventory', 'session']);
  expect(requests.filter(request => request.method === 'turn.submit')).toHaveLength(0);
  expect(requests.filter(request => request.method === 'sessions.list')).toHaveLength(0);
});
