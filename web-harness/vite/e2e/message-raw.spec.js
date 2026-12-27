import { test, expect } from '@playwright/test';

// Synthetic messages only: no provider, existing conversation or live server is used.
const id = letter => `sha256:${letter.repeat(64)}`;
const source = '\n# Heading\n\n**bold** and [link](https://example.com)\n\n```scala\nval text = "<raw>"\n```\n\n  indented\ttext\n<img src=x onerror=alert(1)>\n' + 'long-source-'.repeat(100) + '\n';
const messages = [
  { role: 'user', content: '**Question**' },
  { role: 'reasoning', content: '## Notes\n\n  original spacing\n' },
  { role: 'tool_call', toolName: 'scalamode', content: '{"code":"val n = 1\\nprintln(n)"}' },
  { role: 'tool_call', toolName: 'bash', content: '{"command":"printf \'hello\\n\'"}' },
  { role: 'tool_result', content: '{"exitCode":0,"output":"**literal**\\n```scala\\nval n = 1\\n```"}' },
  { role: 'assistant', content: source },
].map((message, index) => ({
  id: id('abcdef'[index]), ...(index ? { parentId: id('abcdef'[index - 1]) } : {}),
  agentId: 'assistant', timestamp: `2026-01-01T00:00:0${index}Z`, blobIds: [], ...message,
}));
const session = { id: 'raw-fixture', head: id('f'), agentIds: ['assistant'], messageCount: messages.length,
  info: { title: 'Raw fixture' }, revision: 1, meta: { revision: 0 } };

async function setup(page, route, { failOnce = false } = {}) {
  const requests = [];
  let failed = false;
  await page.setViewportSize({ width: 1200, height: 900 });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    requests.push(request);
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'raw-test', identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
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
        if (failOnce && request.params.id === id('b') && !failed) {
          failed = true;
          return ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id,
            error: { code: -32603, message: 'Synthetic read failure' } }));
        }
        const message = messages.find(value => value.id === request.params.id);
        if (!message) throw new Error('Unknown fixture message');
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

async function expectRaw(card, content) {
  await expect(card.getByRole('button', { name: 'Raw', exact: true })).toHaveAttribute('aria-pressed', 'true');
  const raw = card.locator('.message-raw');
  await expect(raw).toBeVisible();
  // textContent (not normalized toHaveText) catches lost whitespace and pretty-printing.
  await expect.poll(() => raw.textContent()).toBe(content);
  await expect(card.locator('.message-body .markdown-view')).toHaveCount(0);
  await expect(raw.locator('*')).toHaveCount(0); // No HTML, images, code highlighting or links.
}

test('Raw is per-card, exact, selectable, keyboard-operable and survives collapse', async ({ page }) => {
  const requests = await setup(page, 'chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  const cards = page.locator('.chat-main .message');
  await expect(cards).toHaveCount(messages.length);
  const card = cards.last();
  const toggle = card.getByRole('button', { name: 'Raw', exact: true });
  await expect(toggle).toHaveAttribute('aria-pressed', 'false');
  await expect(card.locator('.markdown-view h1')).toHaveText('Heading');
  const reads = requests.filter(r => r.method === 'messages.read').length;
  await toggle.focus();
  await page.keyboard.press('Enter');
  await expectRaw(card, source);
  await expect(toggle).toBeFocused();
  expect(requests.filter(r => r.method === 'messages.read')).toHaveLength(reads);
  await expect(cards.first().getByRole('button', { name: 'Raw', exact: true })).toHaveAttribute('aria-pressed', 'false');
  await expect(cards.first().locator('.markdown-view strong')).toHaveText('Question');
  expect(await card.locator('.message-raw').evaluate(element => {
    const selection = window.getSelection();
    const range = document.createRange();
    const text = element.firstChild;
    range.setStart(text, text.textContent.indexOf('**bold**'));
    range.setEnd(text, text.textContent.indexOf('\n\n```scala'));
    selection.removeAllRanges();
    selection.addRange(range);
    return selection.toString();
  })).toBe('**bold** and [link](https://example.com)');
  await card.getByRole('button', { name: 'Collapse message', exact: true }).click();
  await expect(card.locator('.message-raw')).toBeHidden();
  await card.getByRole('button', { name: 'Expand message', exact: true }).click();
  await expectRaw(card, source);
  await page.setViewportSize({ width: 390, height: 844 });
  expect(await card.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
  const size = await toggle.boundingBox();
  expect(size.x + size.width).toBeLessThanOrEqual(390);
  await toggle.focus();
  await page.keyboard.press('Space');
  await expect(toggle).toHaveAttribute('aria-pressed', 'false');
  await expect(card.locator('.message-raw')).toHaveCount(0);
  await expect(card.locator('.markdown-view h1')).toHaveText('Heading');
});

test('Raw expands lazy cards and preserves every role and original tool JSON', async ({ page }) => {
  const requests = await setup(page, 'chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  const cards = page.locator('.chat-main .message');
  await expect(cards).toHaveCount(messages.length);
  for (let index = 0; index < messages.length; index++) {
    const card = cards.nth(index);
    const message = messages[index];
    if (index > 0 && index < 5) {
      await expect(card.getByRole('button', { name: 'Expand message', exact: true })).toBeVisible();
      expect(requests.filter(r => r.method === 'messages.read' && r.params.id === message.id)).toHaveLength(0);
    }
    await card.getByRole('button', { name: 'Raw', exact: true }).click();
    await expectRaw(card, message.content);
    expect(requests.filter(r => r.method === 'messages.read' && r.params.id === message.id)).toHaveLength(1);
    await card.getByRole('button', { name: 'Raw', exact: true }).click();
    await expect(card.locator('.message-raw')).toHaveCount(0);
    await expect(card.locator('.message-body')).toBeVisible();
    await expect(card.getByText('Raw arguments JSON', { exact: true })).toHaveCount(0);
    if (index === 2) {
      await expect(card.locator('.scalamode-tool-call .source-file')).toHaveText('val n = 1\nprintln(n)');
      await expect(card.locator('.scalamode-tool-call details')).toHaveCount(0);
    }
    if (index === 3) {
      await expect(card.locator('.bash-tool-call .terminal-command-body pre')).toHaveText("printf 'hello\n'");
      await expect(card.locator('.bash-tool-call details')).toHaveCount(0);
    }
  }
});

test('Raw retains its mode after a lazy content read failure and retry', async ({ page }) => {
  await setup(page, 'chat', { failOnce: true });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  const card = page.locator('.chat-main .message').nth(1);
  await card.getByRole('button', { name: 'Raw', exact: true }).click();
  await expect(card.getByRole('alert')).toContainText('Synthetic read failure');
  await card.getByRole('button', { name: 'Retry content' }).click();
  await expectRaw(card, messages[1].content);
});

test('Graph message and session-head inspectors both offer Raw', async ({ page }) => {
  await setup(page, 'graph');
  await expect(page.locator('.graph-canvas')).toBeVisible();
  const search = page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' });
  for (const query of [id('f'), 'Raw fixture']) {
    await search.fill(query);
    await page.locator('.graph-search-results button').first().click();
    const card = page.locator('.graph-message-sidebar .message');
    await expect(card.locator('.markdown-view h1')).toHaveText('Heading');
    await card.getByRole('button', { name: 'Raw', exact: true }).click();
    await expectRaw(card, source);
    await card.getByRole('button', { name: 'Raw', exact: true }).click();
    await expect(card.locator('.markdown-view h1')).toHaveText('Heading');
  }
});
