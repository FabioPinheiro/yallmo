import { test, expect } from '@playwright/test';
import { openSettings, closeSettings, settingsPanel, selectAgent } from './settings-helpers.js';

// Synthetic inventory and RPC only: no user sessions or configured providers are accessed.
const id = letter => `sha256:${letter.repeat(64)}`;
const root = { id: id('a'), agentId: 'web-user-test', timestamp: '2026-12-03T16:55:29Z', role: 'user', blobIds: [] };
const older = { ...root, id: id('b'), parentId: root.id, agentId: 'assistant', role: 'assistant', timestamp: '2026-12-03T16:55:29.000000001Z' };
const newer = { ...root, id: id('c'), parentId: root.id, timestamp: '2026-12-03T16:55:30Z' };

const later = { ...newer, parentId: older.id };
async function setup(page, deferredRead = null, initialMessages = [root, older, newer], generation = null) {
  const requests = [], messages = [...initialMessages];
  const sessions = new Map([['main', { id: 'main', head: older.id, agentIds: ['assistant'], info: { title: 'Main' }, revision: 1, meta: { revision: 0 } }]]);
  if (generation) {
    Object.assign(sessions.get('main'), { head: later.id, canContinue: true });
    if (generation.shared) sessions.set('second', { ...sessions.get('main'), id: 'second', info: {} });
  }
  const subscriptions = new Map();
  const ancestry = head => {
    const result = [];
    while (head) {
      const message = messages.find(message => message.id === head);
      if (!message) throw new Error(`Unknown message: ${head}`);
      result.unshift(message); head = message.parentId;
    }
    return result;
  };
  const session = id => ({ ...sessions.get(id), messageCount: ancestry(sessions.get(id).head).length });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    requests.push(request);
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    const publish = (sessionId, newMessages = []) => {
      for (const [subscriptionId, subscription] of subscriptions) {
        if (subscription.scope.kind !== 'all' && subscription.scope.sessionId !== sessionId) continue;
        ws.send(JSON.stringify({
          jsonrpc: '2.0', method: 'events.update', params: {
            subscriptionId, streamId: 'test', nonce: subscription.nonce, sequence: ++subscription.sequence,
            origin: { sessionId },
            change: { kind: 'confirmed', operationId: `operation-${requests.length}`, messages: newMessages, sessions: [session(sessionId)] },
          }
        }));
      }
    };
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'graph-sidebar-test',
        identity: { id: 'test', role: 'operator', agentIds: ['user-test', 'web-user-test'] },
        methods: ['turn.submit', ...(generation ? ['turn.generate'] : []), 'events.subscribe', 'events.unsubscribe', 'sessions.list', 'sessions.state', 'sessions.create', 'sessions.moveHead', 'sessions.rename', 'sessions.archive', 'branches.submit', 'messages.read'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: generation ? ['assistant', 'alternate'] : ['assistant'],
      });
      case 'events.subscribe': {
        const subscriptionId = `sub-${requests.length}`;
        const { scope, nonce } = request.params;
        subscriptions.set(subscriptionId, { scope, nonce, sequence: 0 });
        if (generation && scope.kind === 'all') generation.moveHead = () => {
          const main = sessions.get('main');
          main.head = older.id; main.canContinue = false; main.revision++;
          publish(main.id);
        };
        return reply({
          subscriptionId, streamId: 'test', nonce, startSequence: 0,
          messages: scope.kind === 'all' ? messages : scope.kind === 'session' ? ancestry(sessions.get(scope.sessionId)?.head) : [],
          sessions: scope.kind === 'session' ? sessions.has(scope.sessionId) ? [session(scope.sessionId)] : [] : [...sessions.keys()].map(session),
          pending: [], scope,
        });
      }
      case 'events.unsubscribe': subscriptions.delete(request.params.subscriptionId); return reply({});
      case 'sessions.list': return reply([...sessions.keys()].map(session));
      case 'sessions.state': return reply(session(request.params.sessionId));
      case 'sessions.rename': {
        const target = sessions.get(request.params.sessionId);
        expect(request.params.expectedRevision).toBe(target.meta.revision);
        target.meta = { ...target.meta, revision: target.meta.revision + 1 };
        target.info = request.params.title == null ? {} : { title: request.params.title };
        publish(target.id);
        return reply(session(target.id));
      }
      case 'sessions.archive': {
        const target = sessions.get(request.params.sessionId);
        expect(request.params.expectedRevision).toBe(target.meta.revision);
        target.meta = {
          ...target.meta, revision: target.meta.revision + 1,
          archivedAt: request.params.archived ? '2026-12-03T17:00:00Z' : null
        };
        publish(target.id);
        return reply(session(target.id));
      }
      case 'sessions.create': {
        const { name, head, title } = request.params;
        expect(sessions.has(name)).toBe(false);
        sessions.set(name, { id: name, head, agentIds: ['web-user-test'], info: { title: title ?? `fork-${head}` }, revision: 1 });
        publish(name);
        return reply(session(name));
      }
      case 'sessions.moveHead': {
        const target = sessions.get(request.params.sessionId);
        expect(request.params.expectedHead).toBe(target.head);
        target.head = request.params.head; target.revision++;
        publish(target.id);
        return reply(session(target.id));
      }
      case 'turn.generate': {
        const { source, expectedHead, agentId, mode } = request.params;
        const original = sessions.get(source);
        if (mode.kind === 'continue' && expectedHead !== original.head) {
          return ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, error: { code: -32005, message: 'Head moved' } }));
        }
        generation.finish = () => {
          const fork = mode.kind === 'regenerate';
          const target = fork ? { ...original, id: 'destination', info: {} } : original;
          const answer = { ...older, id: id('e'), agentId, parentId: fork ? root.id : original.head, content: 'Generated answer' };
          messages.push(answer);
          target.head = answer.id; target.canContinue = false; target.revision++;
          sessions.set(target.id, target);
          publish(target.id, [answer]);
          reply({ status: 'succeeded', session: session(target.id), result: { agentId, text: answer.content } });
        };
        return;
      }
      case 'turn.submit': {
        expect(request.params.target.kind).toBe('existing');
        const target = sessions.get(request.params.target.sessionId);
        expect(request.params.expectedHead).toBe(target.head);
        const prompt = { ...root, id: id('d'), agentId: request.params.actingAgentId, parentId: target.head, content: request.params.task.prompt, timestamp: '2026-12-03T17:00:00Z' };
        const answer = { ...older, id: id('e'), parentId: prompt.id, content: 'Synthetic session reply', timestamp: '2026-12-03T17:00:01Z' };
        messages.push(prompt, answer); target.head = answer.id; target.revision++;
        publish(target.id, [prompt, answer]);
        return reply({ status: 'succeeded', session: session(target.id), result: { agentId: 'assistant', text: answer.content } });
      }
      case 'messages.read': {
        const message = messages.find(message => message.id === request.params.id);
        const text = message.content ?? `Body of ${message.id}`;
        const send = () => reply({ header: message, offset: 0, text, total: text.length, eof: true });
        if (deferredRead?.id === message.id) deferredRead.replies.push(send);
        else send();
        return;
      }
      case 'branches.submit': {
        const prompt = { ...root, id: id('f'), parentId: request.params.parentId, content: request.params.task.prompt, timestamp: '2026-12-03T17:01:00Z' };
        const answer = { ...older, id: id('1'), parentId: prompt.id, content: 'Synthetic branch reply', timestamp: '2026-12-03T17:01:01Z' };
        messages.push(prompt, answer);
        return reply({ status: 'succeeded', parentId: request.params.parentId, promptId: prompt.id, head: answer.id, result: { agentId: 'assistant', text: answer.content }, newMessages: [prompt, answer] });
      }
      default: throw new Error(`Unexpected RPC: ${request.method}`);
    }
  }));
  await page.goto('/#/graph');
  await expect(page.locator('.graph-canvas')).toBeVisible();
  await expect(page.locator('.graph-filters select').first()).toHaveValue('siblings');
  return requests;
}

for (const width of [390, 1280]) {
  test(`graph omits the redundant title bar at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await setup(page);
    await expect(page.locator('.toolbar-context')).toBeHidden();
    await expect(page.locator('.graph-page .graph-toolbar')).toHaveCount(0);
    await openSettings(page);
    await expect(settingsPanel(page).getByRole('combobox', { name: 'Branches', exact: true })).toBeVisible();
    await closeSettings(page);
    if (width > 700) {
      await expect(page.locator('.toolbar')).toBeHidden();
      const column = await page.locator('.main-column').boundingBox();
      const content = await page.locator('.content-area').boundingBox();
      expect(content.y).toBe(column.y);
    } else {
      await expect(page.locator('.sidebar-bar')).toBeVisible();
      await openSettings(page);
      await closeSettings(page);
    }
    await page.evaluate(() => { location.hash = '#/chat'; });
    await expect(page.locator('.toolbar-context')).toBeVisible();
    await expect(page.locator('.toolbar-context')).toHaveText('New conversation');
    await expect(page.locator('.toolbar-context')).toHaveAttribute('title', 'New conversation');
  });
}

async function search(page, query) {
  await openSettings(page);
  await page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' }).fill(query);
  await page.locator('.graph-search-results button').first().click();
}

const generationRequests = requests => requests.filter(r => r.method === 'turn.generate');

for (const label of ['Continue', 'Regenerate']) {
  test(`Graph ${label} confirms an explicit source and agent and follows only the destination while paused`, async ({ page }) => {
    const continuing = label === 'Continue';
    const generation = { shared: continuing };
    const requests = await setup(page, null, [root, older, later], generation);
    await selectAgent(page, 'assistant');
    await page.getByLabel('Live', { exact: true }).uncheck();
    await search(page, root.id);
    await expect(page.locator('.graph-message-actions button')).toHaveText(['New Session']);
    await search(page, continuing ? later.id : older.id);
    const sidebar = page.locator('.graph-message-sidebar');
    await sidebar.locator('#graph-composer').fill('keep branch draft');
    const actions = sidebar.locator('.graph-message-actions button');
    await expect(actions).toHaveText([`↻ ${label}`, 'New Session']);
    const generate = actions.first();
    if (continuing) {
      await expect(generate).toBeDisabled();
      await sidebar.getByRole('combobox', { name: 'Source session' }).selectOption('second');
    }
    await generate.click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByRole('button')).toHaveText(['Close', label]);
    await dialog.getByRole('button', { name: 'Close' }).click();
    await generate.click();
    await page.keyboard.press('Escape');
    await expect(dialog).toHaveCount(0);
    await expect(generate).toBeFocused();
    expect(generationRequests(requests)).toHaveLength(0);
    expect(requests.filter(r => r.method === 'events.subscribe')).toHaveLength(1);
    await generate.click();
    const agent = dialog.getByRole('combobox', { name: 'Agent' });
    await expect(agent).toHaveValue('assistant');
    await agent.selectOption('alternate');
    await dialog.getByRole('button', { name: label, exact: true }).click();
    await expect.poll(() => generationRequests(requests).length).toBe(1);
    expect(generationRequests(requests)[0].params).toEqual({
      source: continuing ? 'second' : 'main', expectedHead: later.id, agentId: 'alternate', actingAgentId: 'user-test',
      mode: continuing ? { kind: 'continue' } : { kind: 'regenerate', answerId: older.id },
    });
    await expect(generate).toBeDisabled();
    await expect(sidebar.getByRole('timer', { name: 'Elapsed time since submission' })).toBeVisible();
    await expect(sidebar.getByRole('status')).toContainText(`alternate is working from session ${continuing ? 'second' : 'main'}`);
    const runningRows = page.locator('.conversation-list button').filter({ has: page.locator('.session-running') });
    await expect(runningRows).toHaveAttribute('title', continuing ? 'second' : 'main');
    // Forking and unnamed branch replies do not write to the running source session.
    await expect(actions.last()).toBeEnabled();
    await expect(sidebar.getByRole('button', { name: 'Send reply' })).toBeEnabled();
    generation.finish();
    await expect(sidebar.getByRole('timer')).toHaveCount(0);
    await expect(runningRows).toHaveCount(0);
    await expect(sidebar.locator('.graph-session-metadata dd')).toHaveText([continuing ? 'second' : 'destination', id('e')]);
    await expect(sidebar.locator('.graph-session-message-card')).toContainText('Generated answer');
    expect(requests.filter(r => r.method === 'events.subscribe').map(r => r.params.scope)).toEqual([
      { kind: 'all' }, { kind: 'session', sessionId: continuing ? 'second' : 'destination' },
    ]);
    await expect(page.getByLabel('Live', { exact: true })).not.toBeChecked();
    await search(page, later.id);
    await expect(sidebar.locator('.graph-message-sessions a')).toHaveText(['Main']);
    await expect(sidebar.locator('#graph-composer')).toHaveValue('keep branch draft');
    expect(generationRequests(requests)).toHaveLength(1);
    expect(requests.filter(r => ['turn.submit', 'branches.submit', 'sessions.create', 'sessions.moveHead'].includes(r.method))).toHaveLength(0);
  });
}

test('Graph invalidates a captured confirmation when the historical answer becomes the head', async ({ page }) => {
  const generation = {};
  const requests = await setup(page, null, [root, older, later], generation);
  await selectAgent(page, 'assistant');
  await search(page, older.id);
  await page.getByRole('button', { name: 'Regenerate' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  generation.moveHead();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(generationRequests(requests)).toHaveLength(0);
  await search(page, later.id);
  await expect(page.locator('.graph-message-actions button')).toHaveText(['New Session']);
});

test('Graph never replays a rejected Continue from a paused baseline', async ({ page }) => {
  const generation = {};
  const requests = await setup(page, null, [root, older, later], generation);
  await selectAgent(page, 'assistant');
  await search(page, later.id);
  await page.getByLabel('Live', { exact: true }).uncheck();
  await expect.poll(() => requests.some(r => r.method === 'events.unsubscribe')).toBe(true);
  generation.moveHead();
  const button = page.getByRole('button', { name: 'Continue', exact: true });
  await button.click();
  await page.getByRole('dialog').getByRole('button', { name: 'Continue' }).click();
  await expect(page.locator('.graph-message-info')).toContainText('Head moved');
  await expect(button).toBeDisabled();
  await page.getByLabel('Live', { exact: true }).check();
  await expect(page.locator('.graph-message-actions button')).toHaveText(['New Session']);
  expect(generationRequests(requests)).toHaveLength(1);
});

test('a later graph selection is not replaced when a generation finishes', async ({ page }) => {
  const generation = {};
  const requests = await setup(page, null, [root, older, later], generation);
  await search(page, older.id);
  await page.getByRole('button', { name: 'Regenerate' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Regenerate' }).click();
  await expect.poll(() => generationRequests(requests).length).toBe(1);
  await search(page, later.id);
  generation.finish();
  await expect(page.locator('.graph-message-actions button').first()).toBeEnabled();
  await expect(page.locator('.graph-message-info dd').first()).toHaveText(later.id);
  expect(requests.filter(r => r.method === 'events.subscribe')).toHaveLength(1);
});

test('leaving Graph while regenerating preserves the running state, elapsed time and draft in Chat', async ({ page }) => {
  await page.clock.install();
  const generation = { shared: true };
  const requests = await setup(page, null, [root, older, later], generation);
  await selectAgent(page, 'assistant');
  await search(page, 'Main');
  await page.locator('#graph-composer').fill('keep session draft');
  await search(page, older.id);
  await page.locator('.graph-message-sidebar').getByRole('combobox', { name: 'Source session' }).selectOption('main');
  await page.getByRole('button', { name: 'Regenerate' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Regenerate' }).click();
  await expect.poll(() => generationRequests(requests).length).toBe(1);
  await page.clock.fastForward(3100);
  const mainRow = page.locator('.conversation-list button[title=main]');
  await expect(mainRow).toContainText('· Draft · Running');
  await page.evaluate(() => { location.hash = '#/chat'; });
  await expect(page.locator('#chat-composer')).toHaveValue('keep session draft');
  await expect(page.locator('#new-conversation')).toBeEnabled();
  await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeDisabled();
  const footer = page.locator('.usage-footer-line');
  const timer = footer.getByRole('timer');
  await expect(timer).toHaveText(/· [3-9]s/);
  await expect(page.locator('.messages').getByRole('timer')).toHaveCount(0);
  await page.locator('.conversation-list button[title=second]').click();
  await expect(footer.locator('.usage-progress')).toHaveCount(0);
  await expect(page.locator('.message-fake')).toHaveCount(0);
  await selectAgent(page, 'assistant');
  await page.locator('#chat-composer').fill('independent second draft');
  await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeEnabled();
  await page.clock.fastForward(61000);
  await mainRow.click();
  await expect(page.locator('#chat-composer')).toHaveValue('keep session draft');
  await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeDisabled();
  await expect(timer).toHaveText(/· 1m [4-9]s/);
  generation.finish();
  await expect(page.locator('#new-conversation')).toBeEnabled();
  await expect(timer).toHaveCount(0);
  await expect(mainRow).not.toContainText('Running');
  await expect(page.locator('.toolbar-context')).toHaveText('Main');
  await expect(page.locator('#chat-composer')).toHaveValue('keep session draft');
  expect(requests.some(r => r.params.scope?.sessionId === 'destination')).toBe(false);
});

test('on narrow screens Enter inserts a newline in both Graph reply editors', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 800 });
  const requests = await setup(page);
  await selectAgent(page, 'assistant');
  const draft = page.locator('#graph-composer');
  const send = page.getByRole('button', { name: 'Send reply', exact: true });
  for (const target of [older.id, 'Main']) {
    await search(page, target);
    await draft.fill('First line');
    await expect(send).toBeEnabled();
    await draft.press('End');
    await draft.press('Enter');
    await expect(draft).toHaveValue('First line\n');
  }
  expect(requests.filter(r => ['turn.submit', 'branches.submit'].includes(r.method))).toHaveLength(0);
  await page.keyboard.insertText('Second line');
  await send.click();
  await expect.poll(() => requests.find(r => r.method === 'turn.submit')?.params.task.prompt).toBe('First line\nSecond line');
});

test('session replies update the session while direct message replies remain unnamed branches', async ({ page }) => {
  const requests = await setup(page);
  const sidebar = page.locator('.graph-message-sidebar');
  await search(page, newer.id);
  await expect(sidebar.getByRole('heading', { name: 'Message information', exact: true })).toBeVisible();
  for (const text of [
    'Creates a new session here without changing existing sessions or running an agent.',
    'No children.', 'No sessions point to this message.', 'Child messages', 'Sessions at this message', 'Reply (new branch)',
  ]) await expect(sidebar.getByText(text, { exact: true })).toHaveCount(0);
  await expect(sidebar.locator('.graph-composer-parent')).toHaveCount(0);
  await expect(sidebar.getByRole('textbox', { name: 'Reply message', exact: true })).toBeVisible();
  const layout = await sidebar.locator('.graph-message-info dl').evaluate(dl => {
    const label = dl.querySelector('dt').getBoundingClientRect(), value = dl.querySelector('dd').getBoundingClientRect();
    return { labelY: label.y, valueY: value.y, labelRight: label.right, valueX: value.x };
  });
  expect(Math.abs(layout.labelY - layout.valueY)).toBeLessThan(5);
  expect(layout.valueX).toBeGreaterThan(layout.labelRight);
  await sidebar.locator('dd').getByRole('button', { name: root.id, exact: true }).click();
  await expect(sidebar.getByRole('heading', { name: 'Children & Sessions', exact: true })).toBeVisible();
  await expect(sidebar.locator('.graph-message-children li')).toHaveText([newer.id, older.id]);
  await expect(sidebar.locator('.graph-message-children small')).toHaveCount(0);
  await expect(sidebar.locator('.graph-message-children')).toHaveCSS('list-style-type', 'disc');
  await sidebar.locator('.graph-message-children').getByRole('button', { name: older.id, exact: true }).click();
  await expect(sidebar.getByText('Message identity', { exact: true })).toHaveCount(0);
  await sidebar.locator('#graph-composer').fill('retained branch draft');
  await sidebar.locator('.graph-message-sessions').getByRole('link', { name: 'Main', exact: true }).click();
  await expect(sidebar.getByRole('heading', { name: 'Session information', exact: true })).toBeVisible();
  await expect(sidebar.getByText('Target message', { exact: true })).toHaveCount(0);
  await expect(sidebar.locator('.graph-session-message-card .message')).toContainText(`Body of ${older.id}`);
  for (const text of [
    'Reply to session', 'Continues this session and updates its head.', 'Reply message',
    'Moves only this session’s pointer; saved messages are unchanged.',
  ]) await expect(sidebar.getByText(text, { exact: true })).toHaveCount(0);
  await expect(sidebar.getByRole('textbox', { name: 'Reply message', exact: true })).toBeVisible();
  await expect(sidebar.locator('#graph-composer')).toHaveValue('');
  await sidebar.locator('#graph-composer').fill('session reply draft');
  await page.getByLabel('Live', { exact: true }).uncheck();
  await sidebar.getByRole('combobox', { name: 'Session head target message' }).selectOption(newer.id);
  await sidebar.getByRole('button', { name: 'Update head', exact: true }).click();
  await expect(sidebar.locator('.graph-session-metadata dd').nth(1)).toHaveText(newer.id);
  await expect(sidebar.locator('.graph-session-message-card .message')).toContainText(`Body of ${newer.id}`);
  await expect(sidebar.locator('#graph-composer')).toHaveValue('session reply draft');
  await selectAgent(page, 'assistant');
  await sidebar.getByRole('button', { name: 'Send reply', exact: true }).click();
  await expect.poll(() => requests.filter(r => r.method === 'turn.submit').length).toBe(1);
  expect(requests.find(r => r.method === 'turn.submit').params.target).toEqual({ kind: 'existing', sessionId: 'main' });
  await expect(sidebar.locator('.graph-session-metadata dd').nth(1)).toHaveText(id('e'));
  await expect(sidebar.locator('.graph-session-message-card .message')).toContainText('Synthetic session reply');
  expect(requests.filter(r => r.method === 'branches.submit')).toHaveLength(0);
  await search(page, older.id);
  await expect(sidebar.locator('#graph-composer')).toHaveValue('retained branch draft');
  await sidebar.getByRole('button', { name: 'Send reply', exact: true }).click();
  await expect.poll(() => requests.filter(r => r.method === 'branches.submit').length).toBe(1);
  expect(requests.find(r => r.method === 'branches.submit').params.parentId).toBe(older.id);
  await expect(sidebar.locator('.graph-message-info dd').first()).toHaveText(id('1'));
  await expect(sidebar.getByText('Synthetic branch reply', { exact: true })).toBeVisible();
  await search(page, 'Main');
  await expect(sidebar.locator('.graph-session-metadata dd').nth(1)).toHaveText(id('e'));
  expect(requests.filter(r => r.method === 'turn.submit')).toHaveLength(1);
  await expect(page.locator('.graph-inspector, .graph-card-layer')).toHaveCount(0);
});

test('create a session from Message information without changing existing sessions or running inference', async ({ page }) => {
  const requests = await setup(page);
  const sidebar = page.locator('.graph-message-sidebar');
  await search(page, older.id);
  await expect(sidebar.locator('.graph-message-sessions a')).toHaveText(['Main']);
  await expect(sidebar.locator('.graph-message-sessions')).toHaveCSS('list-style-type', 'disc');
  await expect(sidebar.locator('.graph-message-sessions li')).toHaveText(['Main']);
  await expect(sidebar.locator('.graph-message-sessions button, .graph-message-sessions small')).toHaveCount(0);
  await page.getByLabel('Live', { exact: true }).uncheck();
  const newSession = sidebar.getByRole('button', { name: 'New Session', exact: true });
  const layout = await sidebar.locator('.graph-relations-heading').evaluate(row => {
    const button = row.querySelector('button').getBoundingClientRect();
    const heading = row.querySelector('h3').getBoundingClientRect();
    return {
      headingRight: heading.right, buttonLeft: button.left,
      centerDifference: Math.abs(button.y + button.height / 2 - heading.y - heading.height / 2)
    };
  });
  expect(layout.headingRight).toBeLessThan(layout.buttonLeft);
  expect(layout.centerDifference).toBeLessThan(2);
  await expect(sidebar.locator('.graph-relations-heading > :first-child')).toHaveText('Children & Sessions');
  await newSession.click();
  const dialog = page.getByRole('dialog', { name: 'Create Session', exact: true });
  await expect(dialog.getByRole('textbox', { name: 'Session title', exact: true })).toHaveValue(`fork-${older.id}`);
  expect(requests.filter(r => r.method === 'sessions.create')).toHaveLength(0);
  await dialog.getByRole('button', { name: 'Create Session', exact: true }).click();
  await expect.poll(() => requests.filter(r => r.method === 'sessions.create').length).toBe(1);
  const created = requests.find(r => r.method === 'sessions.create').params;
  expect(created.head).toBe(older.id);
  await expect(sidebar.locator('.graph-message-sessions a')).toHaveCount(2);
  expect(await sidebar.locator('.graph-message-sessions a').allTextContents()).toEqual(expect.arrayContaining(['Main', created.title]));
  await sidebar.locator('.graph-message-sessions').getByRole('link', { name: created.title, exact: true }).click();
  await expect(sidebar.getByRole('heading', { name: 'Session information', exact: true })).toBeVisible();
  await expect(sidebar.locator('.graph-session-metadata dd').first()).toHaveText(created.name);
  await expect(sidebar.locator('.graph-session-metadata dd').nth(1)).toHaveText(older.id);
  await search(page, 'Main');
  await expect(sidebar.locator('.graph-session-metadata dd').nth(1)).toHaveText(older.id);
  expect(requests.filter(r => ['turn.submit', 'branches.submit', 'sessions.moveHead'].includes(r.method))).toHaveLength(0);
});

test('message and session details have only Focus, with no Close or Information buttons', async ({ page }) => {
  await setup(page);
  const sidebar = page.locator('.graph-message-sidebar');
  await expect(page.locator('.graph-info-toggle')).toHaveCount(0);
  await expect(sidebar).toHaveAttribute('aria-hidden', 'true');
  await search(page, root.id);
  await expect(sidebar.locator('.graph-info-actions button')).toHaveText(['Focus']);
  await expect(sidebar.getByRole('button', { name: 'Close information panel', exact: true })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(sidebar).toHaveAttribute('aria-hidden', 'true');
  await expect(page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' })).toBeFocused();
  await search(page, root.id);
  await expect(sidebar.getByRole('heading', { name: 'Message information', exact: true })).toBeVisible();
  await page.locator('.graph-canvas').click({ position: { x: 5, y: 5 } });
  await expect(sidebar).toHaveAttribute('aria-hidden', 'true');
  await search(page, 'Main');
  await expect(sidebar.getByRole('heading', { name: 'Session information', exact: true })).toBeVisible();
  await expect(sidebar.locator('.graph-info-actions button')).toHaveText(['Focus']);
  await expect(sidebar.getByRole('button', { name: 'Close information panel', exact: true })).toHaveCount(0);
  await expect(page.locator('.graph-info-toggle')).toHaveCount(0);
});

test('session message cards follow the head and ignore late reads for previous heads', async ({ page }) => {
  const deferredRead = { id: older.id, replies: [] };
  await setup(page, deferredRead);
  await search(page, 'Main');
  const sidebar = page.locator('.graph-message-sidebar');
  await expect.poll(() => deferredRead.replies.length).toBe(1);
  await sidebar.getByRole('combobox', { name: 'Session head target message' }).selectOption(newer.id);
  await sidebar.getByRole('button', { name: 'Update head', exact: true }).click();
  const card = sidebar.locator('.graph-session-message-card .message');
  await expect(sidebar.locator('.graph-session-metadata dd').nth(1)).toHaveText(newer.id);
  await expect(card).toHaveCount(0);
  // The repository deliberately serializes different message reads. Complete the old read only after the head changes.
  deferredRead.replies[0]();
  await expect(card).toContainText(`Body of ${newer.id}`);
  await expect(card).not.toContainText(`Body of ${older.id}`);
});

test('Session information shows loaded skills from its head ancestry and updates when the head moves', async ({ page }) => {
  const load = { ...root, id: id('9'), role: 'tool_result', timestamp: '2026-12-03T16:55:28Z', loadedSkills: ['zeta', 'guide'] };
  const branch = { ...load, id: id('8'), parentId: root.id, loadedSkills: ['branch-only', 'guide/details.md'] };
  const unrelated = { ...load, id: id('7'), loadedSkills: ['unrelated'] };
  const deferredRead = { id: older.id, replies: [] };
  await setup(page, deferredRead, [load, { ...root, parentId: load.id }, older, newer, branch, unrelated]);
  await search(page, 'Main');
  const sidebar = page.locator('.graph-message-sidebar');
  const loaded = sidebar.locator('.graph-loaded-skills');
  await expect(sidebar.getByRole('heading', { name: 'Loaded skills', exact: true })).toHaveCount(1);
  await expect(loaded.locator('li')).toHaveText(['guide', 'zeta']);
  await expect.poll(() => deferredRead.replies.length).toBe(1);
  // The list comes from known headers; it must not wait for the full message-body read.
  await expect(sidebar.locator('.graph-session-message-card .message')).toHaveCount(0);
  await sidebar.getByRole('combobox', { name: 'Session head target message' }).selectOption(branch.id);
  await sidebar.getByRole('button', { name: 'Update head', exact: true }).click();
  await expect(loaded.locator('li')).toHaveText(['branch-only', 'guide', 'guide/details.md', 'zeta']);
  await expect(loaded).not.toContainText('unrelated');
  deferredRead.replies[0]();
  await sidebar.getByRole('combobox', { name: 'Session head target message' }).selectOption(older.id);
  await sidebar.getByRole('button', { name: 'Update head', exact: true }).click();
  await expect(loaded.locator('li')).toHaveText(['guide', 'zeta']);
  await search(page, older.id);
  await expect(sidebar.getByRole('heading', { name: 'Message information', exact: true })).toBeVisible();
  await expect(loaded.locator('li')).toHaveText(['guide', 'zeta']);
});

test('history focus and message navigation use the resized graph viewport, not the sidebar area', async ({ page }) => {
  await page.setViewportSize({ width: 1600, height: 900 });
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await setup(page);
  const viewport = page.locator('.graph-viewport');
  const fullWidth = (await viewport.boundingBox()).width;
  await search(page, 'Main');
  const sidebar = page.locator('.graph-message-sidebar');
  const canvas = page.locator('.graph-canvas');
  const focus = sidebar.locator('.graph-info-heading').getByRole('button', { name: 'Focus', exact: true });
  await expect(sidebar.locator('.graph-info-actions button')).toHaveText(['Focus']);
  await expect(sidebar.getByRole('button', { name: 'Highlight history / focus', exact: true })).toHaveCount(0);
  await expect(sidebar.locator('.graph-info-body').getByRole('button', { name: 'Focus', exact: true })).toHaveCount(0);
  const sessionIdentity = sidebar.locator('.graph-session-metadata dd').first().getByRole('link', { name: 'main', exact: true });
  await expect(sessionIdentity).toHaveAttribute('href', '#/graph');
  const geometry = () => canvas.evaluate(canvas => {
    const cy = canvas._cyreg.cy;
    const bounds = cy.elements('.history').not('.filtered').renderedBoundingBox();
    return {
      width: cy.width(), height: cy.height(), canvasWidth: canvas.clientWidth,
      centerError: Math.abs((bounds.x1 + bounds.x2) / 2 - cy.width() / 2),
      left: bounds.x1, right: bounds.x2, top: bounds.y1, bottom: bounds.y2,
      zoom: cy.zoom(), pan: cy.pan(), positions: cy.nodes().map(node => [node.id(), node.position()])
    };
  });
  const layout = await sidebar.evaluate(panel => {
    const viewport = panel.parentElement.querySelector('.graph-viewport');
    const graph = viewport.getBoundingClientRect(), details = panel.getBoundingClientRect();
    return {
      siblings: viewport.parentElement === panel.parentElement && !viewport.contains(panel),
      graphRight: graph.right, sidebarLeft: details.left, combined: graph.width + details.width
    };
  });
  expect(layout.siblings).toBe(true);
  expect(layout.graphRight).toBeLessThanOrEqual(layout.sidebarLeft);
  expect(layout.combined).toBeCloseTo(fullWidth, 0);
  await focus.click();
  await expect.poll(async () => (await geometry()).centerError).toBeLessThan(1);
  const before = await geometry();
  expect(before.width).toBeCloseTo(fullWidth - 560, 0);
  expect(before.width).toBe(before.canvasWidth);
  expect(before.left).toBeGreaterThanOrEqual(0);
  expect(before.right).toBeLessThanOrEqual(before.width);
  expect(before.top).toBeGreaterThanOrEqual(0);
  expect(before.bottom).toBeLessThanOrEqual(before.height);
  await page.getByRole('separator', { name: 'Resize information panel' }).focus();
  await page.keyboard.press('Shift+ArrowLeft');
  await expect(sidebar).toHaveCSS('width', '640px');
  await expect.poll(async () => (await geometry()).width).toBeCloseTo(before.width - 80, 0);
  const resized = await geometry();
  expect(resized.zoom).toBe(before.zoom);
  expect(resized.pan).toEqual(before.pan);
  expect(resized.positions).toEqual(before.positions);
  await focus.click();
  await expect.poll(async () => (await geometry()).centerError).toBeLessThan(1);
  await canvas.evaluate(canvas => { canvas._cyreg.cy.panBy({ x: 180, y: 80 }); });
  await sessionIdentity.click();
  await expect.poll(async () => (await geometry()).centerError).toBeLessThan(1);
  await expect(sidebar.getByRole('heading', { name: 'Session information', exact: true })).toBeVisible();
  await search(page, root.id);
  await expect(sidebar.locator('.graph-info-actions button')).toHaveText(['Focus']);
  const identity = sidebar.locator('.graph-message-info dd').first().getByRole('link', { name: root.id, exact: true });
  await expect(identity).toHaveAttribute('href', '#/graph');
  await canvas.evaluate(canvas => { canvas._cyreg.cy.panBy({ x: 180, y: 80 }); });
  await focus.click();
  const selectedPosition = await canvas.evaluate(canvas => {
    const cy = canvas._cyreg.cy;
    return { id: cy.nodes(':selected').data('rawId'), x: cy.nodes(':selected').renderedPosition().x, center: cy.width() / 2 };
  });
  expect(selectedPosition.id).toBe(root.id);
  expect(selectedPosition.x).toBeCloseTo(selectedPosition.center, 0);
  await canvas.evaluate(canvas => { canvas._cyreg.cy.panBy({ x: -180, y: 40 }); });
  await identity.click();
  await expect.poll(() => canvas.evaluate(canvas => {
    const cy = canvas._cyreg.cy;
    return Math.abs(cy.nodes(':selected').renderedPosition().x - cy.width() / 2);
  })).toBeLessThan(1);
  await focus.focus();
  await page.keyboard.press('Escape');
  await expect.poll(async () => (await viewport.boundingBox()).width).toBeCloseTo(fullWidth, 0);
});

test('shared sidebar resizes by pointer and keyboard and remains contained on mobile', async ({ page }) => {
  await page.setViewportSize({ width: 1600, height: 900 });
  await setup(page);
  await search(page, root.id);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const sidebar = page.locator('.graph-message-sidebar');
  const handle = page.getByRole('separator', { name: 'Resize information panel' });
  await expect(sidebar).toHaveCSS('width', '560px');
  const grip = await handle.boundingBox();
  await page.mouse.move(grip.x + 12, grip.y + 100);
  await page.mouse.down();
  await page.mouse.move(grip.x - 148, grip.y + 100, { steps: 5 });
  await page.mouse.up();
  await expect(sidebar).toHaveCSS('width', '720px');
  await handle.focus();
  await page.keyboard.press('ArrowRight');
  await expect(sidebar).toHaveCSS('width', '696px');
  await page.setViewportSize({ width: 358, height: 740 });
  await expect(page.locator('.graph-stage')).toHaveClass(/is-stacked/);
  await expect.poll(async () => (await sidebar.boundingBox()).width).toBeLessThanOrEqual(358);
  const mobile = await sidebar.boundingBox();
  expect(mobile.x).toBeGreaterThanOrEqual(0);
  expect(mobile.x + mobile.width).toBeLessThanOrEqual(358);
  const mobileGraph = await page.locator('.graph-viewport').boundingBox();
  expect(mobileGraph.y + mobileGraph.height).toBeLessThanOrEqual(mobile.y + 1);
  expect(mobileGraph.height).toBeGreaterThan(100);
  await expect(sidebar.locator('#graph-composer')).toBeVisible();
  await page.setViewportSize({ width: 1600, height: 900 });
  await expect(page.locator('.graph-stage')).not.toHaveClass(/is-stacked/);
  await expect(sidebar).toHaveCSS('width', '696px');
  await handle.focus();
  await page.keyboard.press('Escape');
  await expect(sidebar).toHaveAttribute('aria-hidden', 'true');
  await expect(page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' })).toBeFocused();
});

for (const width of [1280, 358]) {
  test(`global DEBUG shows IDs only inside expanded message bodies at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    await setup(page);
    await search(page, 'Main');
    await page.evaluate(() => { location.hash = '#/chat'; });
    const toggle = page.locator('.debug-toggle');
    const card = page.locator('.message-user').first();
    const identity = card.locator('.message-debug-identity');
    await expect(toggle).toHaveAttribute('aria-pressed', 'false');
    await expect(page.getByText('Message identity', { exact: true })).toHaveCount(0);
    await expect(identity).toBeHidden();
    await openSettings(page);
    await toggle.focus();
    await page.keyboard.press('Space');
    await expect(toggle).toHaveAttribute('aria-pressed', 'true');
    await closeSettings(page);
    await expect(identity).toBeVisible();
    await expect(identity.locator('code')).toHaveText([`Message ID: ${root.id}`, 'Parent: (root)']);
    await expect(page.locator('.message-assistant .message-debug-identity code').nth(1)).toHaveText(`Parent: ${root.id}`);
    const layout = await identity.evaluate(panel => {
      const body = panel.parentElement, card = panel.closest('.message');
      const r = panel.getBoundingClientRect(), c = card.getBoundingClientRect();
      return {
        position: getComputedStyle(panel).position, firstInBody: body.firstElementChild === panel,
        left: r.left, right: r.right, cardLeft: c.left, cardRight: c.right,
        overflow: panel.scrollWidth > panel.clientWidth
      };
    });
    expect(layout.position).toBe('static');
    expect(layout.firstInBody).toBe(true);
    expect(layout.left).toBeGreaterThanOrEqual(layout.cardLeft);
    expect(layout.right).toBeLessThanOrEqual(Math.min(layout.cardRight, width));
    expect(layout.overflow).toBe(false);
    await card.getByRole('button', { name: 'Collapse message', exact: true }).click();
    await expect(identity).toBeHidden();
    await expect(toggle).toHaveAttribute('aria-pressed', 'true');
    await card.getByRole('button', { name: 'Expand message', exact: true }).click();
    await expect(identity).toBeVisible();
    await openSettings(page);
    await toggle.click();
    await closeSettings(page);
    await expect(identity).toBeHidden();
    await expect(card.locator('.message-body')).toBeVisible();
    // The global setting also reaches separately mounted graph message cards, without a reload.
    await openSettings(page);
    await toggle.click();
    await closeSettings(page);
    await page.evaluate(() => { location.hash = '#/graph'; });
    await search(page, older.id);
    const graphIdentity = page.locator('.graph-message-sidebar .message-debug-identity');
    await expect(toggle).toHaveAttribute('aria-pressed', 'true');
    await expect(graphIdentity).toBeVisible();
    await expect(graphIdentity.locator('code')).toHaveText([`Message ID: ${older.id}`, `Parent: ${root.id}`]);
    await openSettings(page);
    await toggle.click();
    await closeSettings(page);
    await expect(graphIdentity).toBeHidden();
  });
}

test('graph identity values and actions fit a narrow docked pane without horizontal scrolling', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await setup(page);
  await search(page, newer.id);
  const sidebar = page.locator('.graph-message-sidebar');
  await page.getByRole('separator', { name: 'Resize information panel' }).focus();
  await page.keyboard.press('Home');
  await expect(sidebar).toHaveCSS('width', '320px');
  for (const width of [1280, 358, 280]) {
    await page.setViewportSize({ width, height: 740 });
    const fields = sidebar.locator('.graph-message-info dl');
    await fields.scrollIntoViewIfNeeded();
    const layout = await fields.evaluate(dl => {
      const label = dl.querySelector('dt').getBoundingClientRect(), value = dl.querySelector('dd').getBoundingClientRect();
      const body = dl.closest('.graph-info-body'), panel = dl.closest('.graph-message-sidebar');
      const r = panel.getBoundingClientRect();
      return {
        labelBottom: label.bottom, valueTop: value.top, left: r.left, right: r.right,
        overflow: body.scrollWidth > body.clientWidth,
        contentFits: [...dl.querySelectorAll('dd')].every(dd => dd.scrollWidth <= dd.clientWidth)
      };
    });
    expect(layout.valueTop).toBeGreaterThanOrEqual(layout.labelBottom);
    expect(layout.left).toBeGreaterThanOrEqual(0);
    expect(layout.right).toBeLessThanOrEqual(width);
    expect(layout.overflow).toBe(false);
    expect(layout.contentFits).toBe(true);
    const action = sidebar.getByRole('button', { name: 'New Session', exact: true });
    await action.scrollIntoViewIfNeeded();
    const box = await action.boundingBox();
    expect(box.x).toBeGreaterThanOrEqual(layout.left);
    expect(box.x + box.width).toBeLessThanOrEqual(layout.right);
  }
});


test('Auto-read has a stable label and the same pressed styling as DEBUG', async ({ page }) => {
  await setup(page);
  await openSettings(page);
  const autoRead = page.locator('#auto-read');
  const debug = page.getByRole('button', { name: 'DEBUG', exact: true });
  await expect(autoRead).toHaveText('🔊 Auto-read');
  await expect(autoRead).toHaveAttribute('aria-pressed', 'false');
  const colors = button => button.evaluate(node => {
    const style = getComputedStyle(node);
    return [style.backgroundColor, style.borderColor, style.color];
  });
  const inactive = await colors(autoRead);
  await autoRead.focus();
  await page.keyboard.press('Space');
  await expect(autoRead).toHaveAttribute('aria-pressed', 'true');
  await expect(autoRead).toHaveText('🔊 Auto-read');
  await debug.click();
  expect(await colors(autoRead)).toEqual(await colors(debug));
  expect(await colors(autoRead)).not.toEqual(inactive);
  await autoRead.click();
  await expect(autoRead).toHaveAttribute('aria-pressed', 'false');
  await expect(autoRead).toHaveText('🔊 Auto-read');
  await page.mouse.move(0, 0);
  expect(await colors(autoRead)).toEqual(inactive);
});


test('archive controls in Chat and Graph hide sessions by default and allow reopening and unarchiving', async ({ page }) => {
  const requests = await setup(page);
  const sidebar = page.locator('.graph-message-sidebar');
  const conversations = page.locator('.conversation-list');
  await search(page, 'Main');
  await sidebar.locator('#graph-composer').fill('keep this draft');
  const archive = sidebar.getByRole('button', { name: 'Archive', exact: true });
  await expect(archive).toBeEnabled();
  await expect(sidebar.getByRole('button', { name: 'Reload history', exact: true })).toBeVisible();
  await archive.focus();
  await page.keyboard.press('Enter');
  await expect(sidebar.getByRole('button', { name: 'Unarchive', exact: true })).toBeEnabled();
  await expect(conversations.getByRole('button')).toHaveCount(0);
  await expect(sidebar.locator('#graph-composer')).toHaveValue('keep this draft');
  await page.getByRole('checkbox', { name: 'Show archived', exact: true }).check();
  await expect(conversations.getByRole('button')).toHaveCount(1);
  await expect(conversations).toContainText('Archived');
  await page.getByRole('checkbox', { name: 'Show archived', exact: true }).uncheck();
  await page.getByRole('link', { name: 'Chat', exact: true }).click();
  await expect(page.locator('.chat-main')).toBeVisible();
  await page.getByRole('checkbox', { name: 'Show archived', exact: true }).check();
  await conversations.getByRole('button').click();
  await expect(page.locator('#chat-composer')).toHaveValue('keep this draft');
  const unarchive = page.locator('.chat-heading').getByRole('button', { name: 'Unarchive', exact: true });
  await expect(unarchive).toBeEnabled();
  await unarchive.click();
  await page.getByRole('checkbox', { name: 'Show archived', exact: true }).uncheck();
  await expect(conversations.getByRole('button')).toHaveCount(1);
  await expect(conversations).not.toContainText('Archived');
  await expect(page.locator('.chat-heading').getByRole('button', { name: 'Archive', exact: true })).toBeEnabled();
  expect(requests.filter(r => r.method === 'sessions.archive').map(r => r.params)).toEqual([
    { sessionId: 'main', expectedRevision: 0, archived: true },
    { sessionId: 'main', expectedRevision: 1, archived: false },
  ]);
  expect(requests.filter(r => ['turn.submit', 'branches.submit', 'sessions.moveHead'].includes(r.method))).toHaveLength(0);
});

for (const width of [1280, 390]) {
  test(`settings preserves Graph selection, details and draft across desktop sidebar and mobile drawer at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const requests = await setup(page);
    await search(page, older.id);
    const info = page.locator('.graph-message-sidebar');
    await info.locator('#graph-composer').fill('keep graph reply');
    await openSettings(page);
    await page.getByRole('combobox', { name: 'Branches', exact: true }).selectOption('all');
    await page.getByLabel('Live', { exact: true }).uncheck();
    await closeSettings(page);
    const box = await page.locator('.graph-canvas').boundingBox();
    await page.evaluate(() => {
      window.originalGraphCanvas = document.querySelector('.graph-canvas');
      window.originalGraphInfo = document.querySelector('.graph-message-sidebar');
    });
    const subscriptionCount = requests.filter(r => r.method === 'events.subscribe').length;
    await openSettings(page);
    await page.locator('#configured-agent').selectOption('assistant');
    expect(await page.locator('.graph-canvas').boundingBox()).toEqual(box);
    await closeSettings(page);
    expect(await page.evaluate(() => document.querySelector('.graph-canvas') === window.originalGraphCanvas &&
      document.querySelector('.graph-message-sidebar') === window.originalGraphInfo)).toBe(true);
    await expect(info.locator('#graph-composer')).toHaveValue('keep graph reply');
    await expect(info).toHaveAttribute('aria-hidden', 'false');
    await openSettings(page);
    await expect(page.getByRole('combobox', { name: 'Branches', exact: true })).toHaveValue('all');
    await expect(page.getByLabel('Live', { exact: true })).not.toBeChecked();
    expect(requests.filter(r => r.method === 'events.subscribe')).toHaveLength(subscriptionCount);
    await expect(settingsPanel(page).getByRole('heading', { name: 'Live dictation', exact: true })).toBeHidden();
    await closeSettings(page);
  });
}

test('sending a message resets the manual mobile editor size', async ({ page }) => {
  await setup(page);
  await page.evaluate(() => { location.hash = '#/chat'; });
  await page.locator('.conversation-list button[title="main"]').click();
  await selectAgent(page, 'assistant');
  await page.setViewportSize({ width: 390, height: 800 });
  const editor = page.locator('#chat-composer');
  // Wait for the mobile placeholder; the longer desktop hint wraps while the breakpoint changes.
  await expect(editor).toHaveAttribute('placeholder', 'Write a message…');
  const compact = (await editor.boundingBox()).height;
  await editor.fill('send this message');
  await page.locator('.composer-grip').press('ArrowUp');
  expect((await editor.boundingBox()).height).toBeGreaterThan(compact);
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect(editor).toHaveValue('');
  expect((await editor.boundingBox()).height).toBe(compact);
});

test('sidebar Draft indicators follow unsent text independently through navigation, clearing and sending', async ({ page }) => {
  await setup(page);
  const fresh = page.locator('#new-conversation');
  const main = page.locator('.conversation-list button[title="main"]');
  const composer = page.locator('#chat-composer');
  await fresh.click();
  await composer.fill('  \n ');
  await expect(fresh).not.toContainText('Draft');
  await composer.fill('unsent new conversation');
  await expect(fresh).toContainText('· Draft');
  await expect(main).not.toContainText('Draft');

  await main.click();
  await composer.fill('existing conversation');
  await expect(main).toContainText('· Draft');
  await expect(fresh).toContainText('· Draft');
  await composer.clear();
  await expect(main).not.toContainText('Draft');
  await selectAgent(page, 'assistant');
  await composer.fill('send this message');
  await expect(main).toContainText('· Draft');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect(main).not.toContainText('Draft');
  await expect(fresh).toContainText('· Draft');
});

for (const width of [390, 1280]) {
  test(`New conversation resumes the unsent draft from Chat and Graph at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const requests = await setup(page);
    const openNavigation = async () => {
      if (width <= 700) await page.locator('.sidebar-bar').click();
    };
    await openNavigation();
    await page.locator('#new-conversation').click();
    await selectAgent(page, 'assistant');
    const composer = page.locator('#chat-composer');
    await composer.fill('keep my unsent draft');
    // Clicking again while already drafting must not clear the composer.
    await openNavigation();
    await page.locator('#new-conversation').click();
    await expect(composer).toHaveValue('keep my unsent draft');

    await openNavigation();
    await page.locator('.conversation-list button[title="main"]').click();
    await composer.fill('separate saved-session draft');
    await openNavigation();
    await expect(page.getByRole('button', { name: 'Unsent draft', exact: true })).toHaveCount(0);
    await page.locator('#new-conversation').click();
    await expect(composer).toHaveValue('keep my unsent draft');
    await openSettings(page);
    await expect(page.locator('#configured-agent')).toHaveValue('assistant');
    await closeSettings(page);

    await page.evaluate(() => { location.hash = '#/graph'; });
    await expect(page.locator('.graph-canvas')).toBeVisible();
    await openNavigation();
    await page.locator('#new-conversation').click();
    await expect(page).toHaveURL(/#\/chat$/);
    await expect(composer).toHaveValue('keep my unsent draft');
    await openNavigation();
    await page.locator('.conversation-list button[title="main"]').click();
    await expect(composer).toHaveValue('separate saved-session draft');
    expect(requests.filter(r => ['turn.submit', 'branches.submit', 'sessions.create'].includes(r.method))).toHaveLength(0);
  });
}

for (const width of [320, 640, 1280]) {
  test(`header shows the active chat session and follows renaming at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const requests = await setup(page);
    await page.evaluate(() => { location.hash = '#/chat'; });
    if (width <= 700) await page.locator('.sidebar-bar').click();
    await page.locator('.conversation-list button[title="main"]').click();
    const header = page.locator('.toolbar-context');
    await expect(header).toHaveText('Main');
    await expect(header).toHaveAttribute('title', 'Main');
    await openSettings(page);
    await page.locator('#rename-conversation').click();
    const longTitle = 'Planning a very long session name ' + 'x'.repeat(100);
    await page.getByRole('textbox', { name: 'Conversation title', exact: true }).fill(longTitle);
    await page.getByRole('button', { name: 'Save', exact: true }).click();
    await closeSettings(page);
    await expect(header).toHaveText(`${longTitle}`);
    await expect(header).toHaveAttribute('title', `${longTitle}`);
    if (width <= 700) {
      const box = await header.boundingBox();
      const brand = await page.locator('.sidebar-bar').boundingBox();
      const actions = await page.locator('.chat-toolbar-controls').boundingBox();
      expect(box.x + box.width / 2).toBeCloseTo(width / 2, 1);
      expect(box.x).toBeGreaterThanOrEqual(brand.x + brand.width);
      expect(box.x + box.width).toBeLessThanOrEqual(actions.x);
      expect(box.height).toBeLessThan(80);
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    }
    if (width <= 700) await page.locator('.sidebar-bar').click();
    await page.locator('#new-conversation').click();
    await expect(header).toHaveText('New conversation');
    expect(requests.filter(r => ['turn.submit', 'branches.submit'].includes(r.method))).toHaveLength(0);
  });
}

for (const width of [390, 760, 1280]) {
  test(`Chat and Graph controls belong to the right panel at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await setup(page);
    await search(page, 'Main');
    await expect(page.locator('.graph-message-sidebar')).toHaveAttribute('aria-hidden', 'false');
    await page.evaluate(() => { location.hash = '#/chat'; });
    await expect(page.locator('.chat-main')).toBeVisible();
    await expect(page.locator('.chat-main .chat-heading')).toHaveCount(0);
    await openSettings(page);
    const panel = settingsPanel(page);
    await expect(panel.locator('.chat-heading')).toBeVisible();
    await expect(panel.locator('#reload-history')).toBeVisible();
    await expect(panel.locator('#settings-title')).toHaveText('Session:');
    await expect(panel.locator('.settings-general-title')).toHaveText('Controls & settings');
    const row = panel.locator('.conversation-session-actions');
    await expect(row.locator('button:visible')).toHaveText(['Edit', 'Reload', 'Archive', 'Fork']);
    const boxes = await row.locator('button:visible').evaluateAll(buttons => buttons.map(button => {
      const box = button.getBoundingClientRect();
      return { top: box.top, left: box.left, right: box.right };
    }));
    expect(new Set(boxes.map(box => box.top)).size).toBe(1);
    const gaps = boxes.slice(1).map((box, index) => box.left - boxes[index].right);
    for (const gap of gaps) expect(gap).toBeCloseTo(gaps[0], 1);
    expect(boxes.at(-1).right).toBeLessThanOrEqual((await row.boundingBox()).x + (await row.boundingBox()).width);
    const title = await panel.locator('.conversation-title-display h2').boundingBox();
    expect(title.y + title.height).toBeLessThanOrEqual(boxes[0].top);
    await expect(panel).not.toContainText('Changing agent resets provider continuation, not history.');
    const separator = await panel.locator('.settings-page-separator').boundingBox();
    const settings = await panel.locator('.settings-general-title').boundingBox();
    expect(separator.y).toBeGreaterThan(boxes[0].top);
    expect(settings.y).toBeGreaterThan(separator.y);
    await expect(page.locator('.graph-toolbar')).toHaveCount(0);
    await page.locator('#rename-conversation').click();
    await page.getByRole('textbox', { name: 'Conversation title', exact: true }).fill('Retained title draft');
    await closeSettings(page);
    await openSettings(page);
    await expect(page.getByRole('textbox', { name: 'Conversation title', exact: true })).toHaveValue('Retained title draft');
    await closeSettings(page);
    for (let visit = 0; visit < 2; visit++) {
      await page.evaluate(() => { location.hash = '#/graph'; });
      await expect(page.locator('.graph-canvas')).toBeVisible();
      await openSettings(page);
      await expect(panel.locator('.graph-toolbar')).toHaveCount(1);
      await expect(panel.locator('#settings-title')).toHaveText('Graph');
      await expect(panel.locator('.settings-page-separator')).toBeVisible();
      await expect(panel.locator('.settings-general-title')).toHaveText('Controls & settings');
      await expect(page.locator('.chat-heading')).toHaveCount(0);
      await expect(panel.getByRole('searchbox')).toBeVisible();
      await expect(panel.getByRole('combobox', { name: 'Branches', exact: true })).toHaveValue('siblings');
      await closeSettings(page);
      await page.evaluate(() => { location.hash = '#/chat'; });
      await expect(page.locator('.chat-main')).toBeVisible();
      await expect(page.locator('.graph-toolbar')).toHaveCount(0);
    }
    if (width <= 700) {
      await expect(page.locator('#open-settings > span').first()).toHaveText('⋮');
      await expect(page.locator('#open-settings')).toHaveAccessibleName('Open controls and settings');
    }
  });
}

for (const width of [390, 1280]) {
  for (const entry of ['Chat', 'Graph']) {
    test(`${entry} session creation confirms an editable title at ${width}px`, async ({ page }) => {
      await page.setViewportSize({ width, height: 800 });
      const requests = await setup(page);
      await search(page, 'Main');
      if (entry === 'Chat') {
        await page.evaluate(() => { location.hash = '#/chat'; });
        await expect(page.locator('.chat-main')).toBeVisible();
        await page.locator('#chat-composer').fill('keep source draft');
        await openSettings(page);
      } else {
        await search(page, older.id);
      }
      const trigger = entry === 'Chat' ? page.locator('#fork-session')
        : page.locator('.graph-message-sidebar').getByRole('button', { name: 'New Session', exact: true });
      await expect(trigger).toBeEnabled();
      const dialog = page.getByRole('dialog', { name: 'Create Session', exact: true });
      for (const dismiss of ['Cancel', 'Escape']) {
        if (entry === 'Chat') await openSettings(page);
        await trigger.click();
        await expect(dialog).toBeVisible();
        expect(await dialog.evaluate(element => element.matches(':modal'))).toBe(true);
        await expect(dialog.getByRole('textbox', { name: 'Session title', exact: true })).toBeFocused();
        await expect(dialog.getByRole('button')).toHaveText(['Cancel', 'Create Session']);
        if (dismiss === 'Cancel') await dialog.getByRole('button', { name: 'Cancel', exact: true }).click();
        else await page.keyboard.press('Escape');
        await expect(dialog).toBeHidden();
        expect(requests.filter(r => r.method === 'sessions.create')).toHaveLength(0);
        if (entry === 'Chat' && width <= 700) await expect(page.locator('#open-settings')).toBeFocused();
        else await expect(trigger).toBeFocused();
      }
      if (entry === 'Chat') await openSettings(page);
      await trigger.click();
      const title = dialog.getByRole('textbox', { name: 'Session title', exact: true });
      await expect(title).toHaveValue(`fork-${older.id}`);
      await title.fill('   ');
      await expect(dialog.getByRole('button', { name: 'Create Session', exact: true })).toBeDisabled();
      await title.fill(`  ${entry} fork  `);
      await title.press('Enter');
      await expect(dialog).toBeHidden();
      await expect.poll(() => requests.filter(r => r.method === 'sessions.create').length).toBe(1);
      const created = requests.find(r => r.method === 'sessions.create').params;
      expect(created).toEqual({ name: expect.any(String), head: older.id, title: `${entry} fork` });
      expect(created.name).not.toBe('main');
      if (entry === 'Chat') {
        if (await settingsPanel(page).isVisible()) await closeSettings(page);
        await expect(page.locator('#chat-composer')).toHaveValue('keep source draft');
        await expect(page.locator('.toolbar-context')).toHaveText('Main');
      } else {
        await expect(page.locator('.graph-message-sessions')).toContainText('Graph fork');
      }
      if (width <= 700) await page.locator('.sidebar-bar').click();
      await expect(page.locator('.conversation-list')).toContainText(`${entry} fork`);
      expect(requests.filter(r => ['turn.submit', 'branches.submit', 'sessions.moveHead', 'sessions.rename'].includes(r.method))).toHaveLength(0);
    });
  }
}
