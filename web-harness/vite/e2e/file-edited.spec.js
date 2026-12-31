import { test, expect } from '@playwright/test';

// Synthetic RPC messages only: no provider, workspace or live server is used.
const id = index => `sha256:${index.toString(16).padStart(64, '0')}`;
const message = (index, role, content, fields = {}) => ({
  id: id(index), ...(index ? { parentId: id(index - 1) } : {}),
  agentId: 'assistant', timestamp: '2026-01-01T00:00:00Z', blobIds: [], role, content, ...fields,
});
const header = ({ content, ...rest }) => rest;
const tool = call => ({ toolName: 'edit', toolCallId: call });
const legacy = 'Applied 1 edit(s).\n@@ line 1 @@\n- historical old\n+ historical new';
const replacement = 'a'.repeat(511) + '🚀<example-tag> full replacement';

async function install(page) {
  const messages = [
    message(0, 'user', 'Older turn'),
    message(1, 'tool_call', '{}', tool('legacy')),
    message(2, 'tool_result', legacy, tool('legacy')),
    message(3, 'assistant', 'Older answer'),
  ];
  const reads = [];
  const subscriptions = new Map();
  const sessionId = 'file-edited-fixture';
  const summary = () => ({ id: sessionId, head: messages.at(-1).id, agentIds: ['assistant'],
    messageCount: messages.length, revision: messages.length, info: { title: 'File edited fixture' } });
  await page.setViewportSize({ width: 1200, height: 900 });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'file-edit-test', identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
        methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
      });
      case 'sessions.list': return reply([summary()]);
      case 'events.subscribe': {
        const { scope, nonce } = request.params;
        const subscriptionId = `edits-${request.id}`;
        subscriptions.set(subscriptionId, { ws, scope, nonce, sequence: 0 });
        return reply({ subscriptionId, streamId: 'test', nonce, startSequence: 0, pending: [], scope,
          messages: scope.kind === 'session' ? messages.map(header) : [], sessions: [summary()] });
      }
      case 'events.unsubscribe': subscriptions.delete(request.params.subscriptionId); return reply({});
      case 'messages.read': {
        reads.push(request.params.id);
        const message = messages.find(value => value.id === request.params.id);
        return reply({ header: header(message), offset: 0, text: message.content, total: message.content.length, eof: true });
      }
      default: throw new Error(`Unexpected RPC ${request.method}`);
    }
  }));
  return {
    reads,
    confirmEdits(resultCallId = 'edit-1') {
      const args = JSON.stringify({ path: './file.txt', edits: [
        { oldText: 'remove me', newText: '' }, { oldText: 'replace me', newText: replacement },
      ] });
      const batch = [
        message(4, 'user', 'Change the file'),
        message(5, 'tool_call', args, tool('edit-1')),
        message(6, 'tool_call', '{"path":"unrelated"}', { toolName: 'read', toolCallId: 'read-1' }),
        message(7, 'tool_result', 'Applied 2 edits.', { ...tool(resultCallId),
          appliedEdits: [{ startLine: 3, startColumn: 1 }, { startLine: 1, startColumn: 5 }] }),
        message(8, 'tool_result', 'Unrelated', { toolName: 'read', toolCallId: 'read-1' }),
        message(9, 'assistant', 'Done'),
      ];
      messages.push(...batch);
      for (const [subscriptionId, { ws, scope, nonce }] of subscriptions) {
        if (scope.kind !== 'session') continue;
        ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
          subscriptionId, streamId: 'test', nonce, sequence: ++subscriptions.get(subscriptionId).sequence,
          origin: { sessionId }, change: { kind: 'confirmed', operationId: 'edit',
            messages: batch.map(header), sessions: [summary()] },
        } }));
      }
    },
  };
}

async function openTranscript(page) {
  await page.locator('.conversation-list button').filter({ hasText: 'File edited fixture' }).click();
  await page.getByRole('button', { name: 'Compact view', exact: true }).click();
  await expect(page.getByText('Older answer', { exact: true })).toBeVisible();
}

test('live and reopened edit results show summaries then hydrate only the matching call on demand', async ({ page }) => {
  const { reads, confirmEdits } = await install(page);
  await page.goto('/#/chat');
  await openTranscript(page);
  const oldCard = page.locator('.chat-main article').filter({ has: page.getByText('tool_result', { exact: true }) }).first();
  await oldCard.getByRole('button', { name: 'Raw' }).click();
  await expect(oldCard.locator('.message-raw')).toHaveText(legacy);

  confirmEdits();
  for (const reopened of [false, true]) {
    if (reopened) {
      reads.length = 0;
      await page.reload();
      await openTranscript(page);
    }
    await expect(page.getByText('Applied 2 edits.', { exact: true })).toBeVisible();
    const editReads = () => reads.filter(value => [id(5), id(6), id(7)].includes(value));
    expect(editReads()).toEqual([]);
    const diff = page.locator('.file-edit-diff');
    await diff.getByText('Show edit diff', { exact: true }).press('Enter');
    await expect(diff.getByText('./file.txt', { exact: true })).toBeVisible();
    const hunks = diff.getByRole('listitem');
    await expect(hunks.first()).toContainText('Original line 1, column 5');
    await expect(hunks.first().getByRole('region', { name: 'Removed text' })).toHaveText('replace me');
    await expect(hunks.last()).toContainText('Original line 3, column 1');
    await expect(hunks.last()).toContainText('(empty)');
    const added = hunks.first().getByRole('region', { name: 'Added text' });
    await expect(added).toHaveText('a'.repeat(511) + '…');
    await hunks.first().getByRole('button', { name: 'Show full Added text' }).click();
    await expect(added).toHaveText(replacement);
    await expect(added.locator('example-tag')).toHaveCount(0);
    expect(editReads()).toEqual([id(5)]);
  }
});

test('an unmatched edit retains the summary without borrowing another call', async ({ page }) => {
  const { reads, confirmEdits } = await install(page);
  await page.goto('/#/chat');
  await openTranscript(page);
  confirmEdits('no-matching-call');
  await page.getByText('Show edit diff', { exact: true }).click();
  await expect(page.getByText('Original edit arguments unavailable.')).toBeVisible();
  await expect(page.getByText('Applied 2 edits.', { exact: true })).toBeVisible();
  expect(reads.filter(value => [id(5), id(6), id(7)].includes(value))).toEqual([]);
});
