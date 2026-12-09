import { test, expect } from '@playwright/test';
import { selectAgent } from './settings-helpers.js';

for (const terminal of ['succeeded', 'failed', 'unknown']) {
  test(`closed RPC reconnects, preserves draft and recovers ${terminal} without resubmitting`, async ({ page }) => {
    const requests = [], logs = [];
    let sockets = 0, submitted, completed = false, checks = 0, polls = 0, closeRpc;
    page.on('console', message => logs.push(message.text()));
    await page.route('**/auth/session', route => {
      if (++checks > 1) return route.abort('failed'); // Temporary network loss must not unmount Chat.
      return route.fulfill({ json: { username: 'test' } });
    });
    const prompt = {
      id: `sha256:${'a'.repeat(64)}`, agentId: 'user-test', timestamp: '2026-01-01T00:00:00Z',
      role: 'user', content: 'synthetic recovery prompt', blobIds: [],
    };
    const answer = {
      id: `sha256:${'b'.repeat(64)}`, agentId: 'assistant', parentId: prompt.id,
      timestamp: '2026-01-01T00:00:01Z', role: 'assistant',
      content: `synthetic recovered answer ${'long response '.repeat(100)}`, blobIds: [],
    };
    await page.routeWebSocket('**/rpc', ws => {
      sockets++;
      closeRpc = () => ws.close({ code: 1013, reason: 'Synthetic transient closure' });
      ws.onMessage(raw => {
        const request = JSON.parse(String(raw));
        requests.push(request);
        const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
        switch (request.method) {
          case 'initialize': return reply({
            serverInstanceId: 'synthetic-server',
            identity: { id: 'test', role: 'operator', agentIds: ['user-test', 'web-user-test'] },
            methods: ['turn.submit', 'turn.recover', 'events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.ancestors'],
            notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
          });
          case 'sessions.list': return reply(submitted
            ? [{ id: submitted.target.name, agentIds: ['user-test', 'assistant'], messageCount: completed ? 2 : 1 }] : []);
          case 'events.subscribe': {
            const inventory = request.params.scope.kind === 'inventory';
            const history = submitted ? (completed ? [prompt, answer] : [prompt]) : [];
            const messages = inventory ? [] : history;
            return reply({
              subscriptionId: `sub-${requests.length}`, streamId: 'stream', nonce: request.params.nonce,
              startSequence: 0, messages,
              sessions: submitted ? [{
                id: submitted.target.name, agentIds: ['user-test', 'assistant'],
                messageCount: history.length, head: history.at(-1).id, revision: completed ? 2 : 1,
              }] : [], pending: [], scope: request.params.scope,
            });
          }
          case 'events.unsubscribe': return reply({});
          case 'turn.submit': submitted = request.params; return; // Intentionally lose the terminal reply.
          case 'turn.recover':
            polls++;
            expect(request.params.recoveryId).toBe(submitted.recoveryId);
            return reply({ status: completed ? terminal : 'running' });
          default: throw new Error(`Unexpected RPC: ${request.method}`);
        }
      });
    });
    await page.goto('/');
    await selectAgent(page, 'assistant');
    await page.locator('#chat-composer').fill('synthetic recovery prompt');
    await page.getByRole('button', { name: 'Send', exact: true }).click();
    await page.locator('#chat-composer').fill('synthetic next draft');
    expect(submitted.recoveryId).toMatch(/^[a-f0-9-]{36}$/);
    closeRpc();
    await expect(page.getByText(
      'Reconnected. The original turn is still running; following saved progress. No prompt was resent.', { exact: true },
    )).toBeVisible();
    expect(sockets).toBe(2);
    await expect(page.locator('.toast').filter({ hasText: 'Reconnecting to server (attempt 1/5).' })).toBeVisible();
    await expect(page.locator('.toast').filter({ hasText: 'Reconnected to server on attempt 1/5.' })).toBeVisible();
    expect(logs.some(text => text === 'Reconnecting to server (attempt 1/5).')).toBe(true);
    expect(logs.some(text => text.includes('Reconnected to server on attempt 1/5.'))).toBe(true);
    await expect(page.locator('#chat-composer')).toHaveValue('synthetic next draft');
    await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeDisabled();
    completed = true;
    const assistant = page.locator('.message-assistant');
    const answerBody = assistant.getByText(answer.content, { exact: true });
    await expect(answerBody).toBeVisible();
    await expect(assistant.getByRole('button', { name: 'Collapse message', exact: true })).toHaveAttribute('aria-expanded', 'true');
    if (terminal === 'succeeded') {
      await expect(page.locator('.toast').filter({ hasText:
        'Connection recovered. The original turn completed; refreshing saved history. No prompt was resent.',
      })).toBeVisible();
      await expect(page.locator('.chat-notice')).toBeHidden();
      await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeEnabled();
    } else await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeDisabled();
    await assistant.getByRole('button', { name: 'Collapse message', exact: true }).click();
    await expect(answerBody).toBeHidden();
    await assistant.getByRole('button', { name: 'Expand message', exact: true }).click();
    await expect(answerBody).toBeVisible();
    expect(requests.filter(request => request.method === 'turn.submit')).toHaveLength(1);
    expect(polls).toBeGreaterThanOrEqual(2);
    await expect(page.locator('#chat-composer')).toHaveValue('synthetic next draft');
    expect(logs.some(text => text.includes('code=1013') && text.includes('Synthetic transient closure'))).toBe(true);
  });
}
