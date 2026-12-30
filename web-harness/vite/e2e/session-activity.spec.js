import { test, expect } from '@playwright/test';

// One synthetic server shared by independent browser contexts; no providers or real conversations.
function server() {
  const clients = new Set(), running = new Set(), turns = [], requests = [];
  let revision = 1, epoch = 1, counter = 0;
  const message = (n, parentId, role, content) => ({
    id: `sha256:${n.toString(16).padStart(64, '0')}`, parentId, role, content,
    agentId: role === 'user' ? 'user-test' : 'assistant', timestamp: '2026-01-01T00:00:00Z', blobIds: [],
  });
  const histories = new Map(['one', 'two'].map((id, i) => {
    const prompt = message(i * 2 + 1, undefined, 'user', `Saved ${id}`);
    return [id, [prompt, message(i * 2 + 2, prompt.id, 'assistant', `Answer ${id}`)]];
  }));
  const summary = id => ({ id, agentIds: ['user-test', 'assistant'], revision,
    messageCount: histories.get(id)?.length ?? 0, head: histories.get(id)?.at(-1)?.id });
  const emit = (client, sub, change) => client.ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update',
    params: { subscriptionId: sub.id, streamId: `stream-${epoch}`, nonce: sub.nonce,
      sequence: ++sub.sequence, change } }));
  function activity(id, value) {
    if (value) running.add(id); else running.delete(id);
    revision++;
    for (const client of clients) for (const sub of client.subs.values()) {
      if (sub.activity && (sub.scope.kind !== 'session' || sub.scope.sessionId === id))
        emit(client, sub, { kind: 'activity', sessionIds: [id], running: value, revision });
    }
  }
  async function install(context) {
    await context.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
    await context.routeWebSocket('**/rpc', ws => {
      const client = { ws, subs: new Map() };
      clients.add(client);
      ws.onClose(() => clients.delete(client));
      ws.onMessage(raw => {
        const request = JSON.parse(String(raw));
        requests.push(request);
        const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
        switch (request.method) {
          case 'initialize': return reply({ serverInstanceId: `server-${epoch}`,
            identity: { id: 'test', role: 'operator', agentIds: ['user-test'] },
            methods: ['turn.submit', 'turn.generate', 'sessions.activity', 'sessions.moveHead', 'events.subscribe', 'events.unsubscribe'],
            notifications: ['events.update'], maxBlobChunkBytes: 16384,
            configuredAgentIds: ['assistant'], defaultAgentId: 'assistant' });
          case 'events.subscribe': {
            const { scope, nonce, activity: observe } = request.params;
            const sub = { id: `sub-${++counter}`, nonce, scope, activity: observe, sequence: 0 };
            client.subs.set(sub.id, sub);
            return reply({ subscriptionId: sub.id, streamId: `stream-${epoch}`, nonce, startSequence: 0, scope,
              messages: scope.kind === 'all' ? [...histories.values()].flat()
                : scope.kind === 'inventory' ? [] : histories.get(scope.sessionId) ?? [],
              sessions: scope.kind !== 'session' ? [...histories.keys()].map(summary)
                : histories.has(scope.sessionId) ? [summary(scope.sessionId)] : [], pending: [],
              ...(observe ? { activity: { revision, running: [...running] } } : {}) });
          }
          case 'events.unsubscribe': client.subs.delete(request.params.subscriptionId); return reply({});
          case 'blobs.list': return reply([]);
          case 'turn.submit': {
            const id = request.params.target.sessionId ?? request.params.target.name;
            activity(id, true); // No provisional message or tool event: ownership covers the entire turn.
            turns.push({ id, finish(failure = false) {
              const previous = histories.get(id) ?? [];
              const prompt = message(100 + turns.length * 2, previous.at(-1)?.id, 'user', request.params.task.prompt);
              const answer = message(101 + turns.length * 2, prompt.id, 'assistant', `Completed ${id}`);
              histories.set(id, [...previous, prompt, ...(failure ? [] : [answer])]);
              revision++;
              for (const c of clients) for (const sub of c.subs.values()) {
                if (sub.scope.kind !== 'session' || sub.scope.sessionId === id)
                  emit(c, sub, { kind: 'confirmed', operationId: `op-${revision}`,
                    messages: sub.scope.kind === 'inventory' ? [] : histories.get(id), sessions: [summary(id)] });
              }
              activity(id, false);
              reply(failure ? { status: 'failed', acceptance: 'accepted', session: summary(id),
                error: { code: 'execution_failed', message: 'Synthetic failure' } }
                : { status: 'succeeded', session: summary(id), result: { agentId: 'assistant', text: answer.content } });
            } });
            return;
          }
          default: throw new Error(`Unexpected RPC: ${request.method}`);
        }
      });
    });
  }
  return { install, turns, requests, activity,
    disconnect() { for (const client of [...clients]) client.ws.close({ code: 1011, reason: 'Synthetic disconnect' }); },
    restart() { running.clear(); revision = 0; epoch++; this.disconnect(); },
  };
}

for (const failure of [false, true]) for (const midTurn of [false, true]) {
  test(`another device observes a running session and completion without owning the turn: failure=${failure}, midTurn=${midTurn}`,  async ({ browser, baseURL }) => {
    const fixture = server();
    const contexts = await Promise.all([browser.newContext({ baseURL }), browser.newContext({ baseURL })]);
    try {
      await Promise.all(contexts.map(context => fixture.install(context)));
      const actor = await contexts[0].newPage(), observer = await contexts[1].newPage();
      await actor.goto('/#/chat');
      await actor.locator('.conversation-list button[title=one]').click();
      await actor.locator('#chat-composer').fill('Start once');
      if (!midTurn) {
        await observer.goto('/#/chat');
        await observer.locator('.conversation-list button[title=one]').click();
        await observer.locator('#chat-composer').fill('Keep observer draft');
        await expect(observer.getByRole('button', { name: 'Send', exact: true })).toBeEnabled();
      }
      await actor.getByRole('button', { name: 'Send', exact: true }).click();
      await expect.poll(() => fixture.turns.length).toBe(1);
      // A new connection opens mid-turn; it never witnessed admission.
      if (midTurn) {
        await observer.goto('/#/chat');
        await observer.locator('.conversation-list button[title=one]').click();
        await observer.locator('#chat-composer').fill('Keep observer draft');
      }
      const send = observer.getByRole('button', { name: 'Send', exact: true });
      await expect(send).toBeDisabled();
      await expect(observer.locator('.conversation-list button[title=one]')).toContainText('Running');
      await expect(observer.locator('.chat-history')).toContainText('running on the server');
      await expect(observer.getByRole('button', { name: /^Regenerate in new conversation for message/ })).toBeDisabled();
      await observer.locator('#chat-composer').press('Enter');
      expect(fixture.turns).toHaveLength(1);
      // Independent sessions and the unnamed draft remain available.
      await observer.locator('.conversation-list button[title=two]').click();
      await observer.locator('#chat-composer').fill('Independent draft');
      await expect(send).toBeEnabled();
      await observer.locator('#new-conversation').click();
      await observer.locator('#chat-composer').fill('New draft');
      await expect(send).toBeEnabled();
      await observer.locator('.conversation-list button[title=one]').click();
      fixture.turns[0].finish(failure);
      await expect(send).toBeEnabled();
      await expect(observer.locator('#chat-composer')).toHaveValue('Keep observer draft');
      await expect(observer.locator('.session-running')).toHaveCount(0);
      expect(fixture.requests.filter(r => r.method === 'turn.submit')).toHaveLength(1);
      expect(fixture.requests.filter(r => ['turn.recover', 'speech.synthesize'].includes(r.method))).toHaveLength(0);
    } finally { await Promise.all(contexts.map(context => context.close())); }
  });
}

test('Graph observes activity while Live is paused and gates generation, session send and head edits', async ({ page }) => {
  const fixture = server();
  await fixture.install(page.context());
  await page.goto('/#/graph');
  await expect(page.locator('.graph-canvas')).toBeVisible();
  await page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' })
    .fill(`sha256:${'2'.padStart(64, '0')}`);
  await page.locator('.graph-search-results button').first().click();
  const sidebar = page.locator('.graph-message-sidebar');
  const regenerate = sidebar.getByRole('button', { name: 'Regenerate', exact: true });
  await expect(regenerate).toBeEnabled();
  await page.getByLabel('Live', { exact: true }).uncheck();
  fixture.activity('one', true);
  await expect(regenerate).toBeDisabled();
  await expect(sidebar).toContainText('running on the server');
  await sidebar.locator('.graph-message-sessions').getByRole('link', { name: 'one', exact: true }).click();
  await sidebar.locator('#graph-composer').fill('Graph observer draft');
  const send = sidebar.getByRole('button', { name: 'Send reply', exact: true });
  const target = sidebar.getByRole('combobox', { name: 'Session head target message' });
  await expect(send).toBeDisabled();
  await expect(target).toBeDisabled();
  await expect(sidebar.getByRole('button', { name: 'Update head', exact: true })).toBeDisabled();
  fixture.activity('one', false);
  await expect(send).toBeEnabled();
  await expect(target).toBeEnabled();
  await target.selectOption(`sha256:${'1'.padStart(64, '0')}`);
  await expect(sidebar.getByRole('button', { name: 'Update head', exact: true })).toBeEnabled();
  await expect(sidebar.locator('#graph-composer')).toHaveValue('Graph observer draft');
  await expect(page.getByLabel('Live', { exact: true })).not.toBeChecked();
  expect(fixture.requests.filter(r => ['turn.submit', 'turn.generate', 'sessions.moveHead'].includes(r.method))).toHaveLength(0);
});

test('disconnect rebaselines running state and restart cannot retain a stale lock', async ({ page }) => {
  const fixture = server();
  await fixture.install(page.context());
  await page.goto('/#/chat');
  await page.locator('.conversation-list button[title=one]').click();
  await page.locator('#chat-composer').fill('Retained across reconnect');
  const send = page.getByRole('button', { name: 'Send', exact: true });
  await expect(send).toBeEnabled();
  fixture.activity('one', true);
  await expect(send).toBeDisabled();
  const initialConnections = fixture.requests.filter(r => r.method === 'initialize').length;
  fixture.disconnect();
  await expect.poll(() => fixture.requests.filter(r => r.method === 'initialize').length).toBeGreaterThan(initialConnections);
  await expect(page.locator('.chat-history')).toContainText('running on the server');
  await expect(send).toBeDisabled();
  fixture.restart();
  await expect(send).toBeEnabled();
  await expect(page.locator('#chat-composer')).toHaveValue('Retained across reconnect');
  await expect(page.locator('.session-running')).toHaveCount(0);
  expect(fixture.requests.filter(r => ['turn.submit', 'turn.generate', 'turn.recover'].includes(r.method))).toHaveLength(0);
});
