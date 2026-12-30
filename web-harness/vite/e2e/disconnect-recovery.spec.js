import { test, expect } from '@playwright/test';
import { selectAgent } from './settings-helpers.js';
import { setup } from './settings-fixture.js';

test('independent sessions and New conversation stay usable while other turns run', async ({ page }) => {
  const requests = [], turns = [];
  const histories = new Map(['one', 'two'].map((sessionId, index) => [sessionId, [{
    id: `sha256:${String(index + 1).repeat(64)}`, agentId: 'user-test',
    timestamp: '2026-01-01T00:00:00Z', role: 'user', content: `Saved ${sessionId}`, blobIds: [],
  }]]));
  const summary = sessionId => ({ id: sessionId, agentIds: ['user-test', 'assistant'],
    messageCount: histories.get(sessionId).length, head: histories.get(sessionId).at(-1).id, revision: 1 });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    requests.push(request);
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'concurrent-test', identity: { id: 'test', role: 'operator', agentIds: ['user-test'] },
        methods: ['turn.submit', 'events.subscribe', 'events.unsubscribe'], notifications: ['events.update'],
        maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'], defaultAgentId: 'assistant',
      });
      case 'events.subscribe': {
        const { scope, nonce } = request.params;
        return reply({ subscriptionId: `sub-${request.id}`, streamId: 'concurrent', nonce, startSequence: 0,
          messages: scope.kind === 'inventory' ? [] : histories.get(scope.sessionId) ?? [],
          sessions: scope.kind === 'inventory' ? [...histories.keys()].map(summary)
            : histories.has(scope.sessionId) ? [summary(scope.sessionId)] : [], pending: [], scope });
      }
      case 'events.unsubscribe': return reply({});
      case 'blobs.list': return reply([]);
      case 'turn.submit': {
        const sessionId = request.params.target.sessionId ?? request.params.target.name;
        const head = histories.get(sessionId)?.at(-1)?.id;
        const prompt = { id: `sha256:${String(turns.length + 3).repeat(64)}`, parentId: head,
          agentId: 'user-test', timestamp: '2026-01-01T00:00:01Z', role: 'user',
          content: request.params.task.prompt, blobIds: [] };
        const answer = { ...prompt, id: `sha256:${String.fromCharCode(97 + turns.length).repeat(64)}`,
          parentId: prompt.id, agentId: 'assistant', role: 'assistant', content: `Done ${sessionId}` };
        turns.push({ sessionId, finish: () => {
          histories.set(sessionId, [...(histories.get(sessionId) ?? []), prompt, answer]);
          reply({ status: 'succeeded', session: summary(sessionId), result: { agentId: 'assistant', text: answer.content } });
        } });
        return; // Hold each response independently; no provider or tool is contacted.
      }
      default: throw new Error(`Unexpected RPC: ${request.method}`);
    }
  }));
  await page.goto('/#/chat');
  const composer = page.locator('#chat-composer');
  const send = page.getByRole('button', { name: 'Send', exact: true });
  const newConversation = page.locator('#new-conversation');
  for (const [index, sessionId] of ['one', 'two'].entries()) {
    await page.locator(`.conversation-list button[title=${sessionId}]`).click();
    await composer.fill(`Run ${sessionId}`);
    await expect(send).toBeEnabled();
    await send.click();
    await expect.poll(() => turns.length).toBe(index + 1);
    await composer.fill(`Next ${sessionId}`);
    await expect(send).toBeDisabled();
    await expect(newConversation).toBeEnabled();
  }
  await expect(page.locator('.session-running')).toHaveCount(2);
  await newConversation.click();
  await composer.fill('Run new');
  await expect(send).toBeEnabled();
  await send.click();
  await expect.poll(() => turns.length).toBe(3);
  await composer.fill('Next new');
  await expect(page.locator('.session-running')).toHaveCount(3);
  turns[1].finish(); // Reverse completion must clear only session two's pending state.
  await expect(page.locator('.session-running')).toHaveCount(2);
  await expect(composer).toHaveValue('Next new');
  await expect(send).toBeDisabled();
  turns[0].finish();
  await expect(page.locator('.session-running')).toHaveCount(1);
  await page.locator('.conversation-list button[title=one]').click();
  await expect(composer).toHaveValue('Next one');
  await expect(send).toBeEnabled();
  turns[2].finish();
  await expect(page.locator('.session-running')).toHaveCount(0);
  await expect(composer).toHaveValue('Next one');
  await expect(send).toBeEnabled();
  expect(requests.filter(request => request.method === 'turn.submit')).toHaveLength(3);
});

test('dismiss a single notification without interrupting the draft or other timers', async ({ page }) => {
  await page.clock.install();
  await setup(page, { live: false, width: 1200 });
  const composer = page.locator('#chat-composer');
  const notices = page.getByRole('region', { name: 'Notifications' });
  const dismiss = notices.getByRole('button', { name: 'Dismiss notification' });
  await composer.fill('keep this draft');
  await composer.press('Enter'); // No agent selected: add a warning alongside the connection notice.
  await expect(dismiss).toHaveCount(2);
  await notices.locator('.toast-info').getByRole('button').click();
  await expect(dismiss).toHaveCount(1);
  await expect(notices).toContainText('Choose an agent before sending.');
  await expect(composer).toBeFocused();
  await dismiss.focus();
  await page.clock.fastForward(5100);
  await expect(dismiss).toBeVisible();
  await dismiss.press('Enter');
  await expect(dismiss).toHaveCount(0);
  await expect(composer).toBeFocused();
  await expect(composer).toHaveValue('keep this draft');
  await composer.press('Enter');
  await expect(dismiss).toHaveCount(1);
  await dismiss.focus();
  await composer.focus();
  await page.clock.fastForward(5100);
  await expect(dismiss).toHaveCount(0);
});

for (const terminal of ['succeeded', 'failed', 'unknown']) {
  test(`closed RPC reconnects, preserves draft and recovers ${terminal} without resubmitting`, async ({ page }) => {
    const requests = [], logs = [];
    const mobile = terminal === 'succeeded';
    const promptText = mobile ? 'synthetic\nrecovery prompt' : 'synthetic recovery prompt';
    if (mobile) await page.setViewportSize({ width: 390, height: 800 });
    let sockets = 0, submitted, completed = false, checks = 0, polls = 0, closeRpc;
    page.on('console', message => logs.push(message.text()));
    await page.route('**/auth/session', route => {
      if (++checks > 1) return route.abort('failed'); // Temporary network loss must not unmount Chat.
      return route.fulfill({ json: { username: 'test' } });
    });
    const prompt = {
      id: `sha256:${'a'.repeat(64)}`, agentId: 'user-test', timestamp: '2026-01-01T00:00:00Z',
      role: 'user', content: promptText, blobIds: [],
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
    const composer = page.locator('#chat-composer');
    const recoveryStatus = page.locator('.messages > .message-fake');
    const footer = page.locator('.usage-footer-line');
    const timer = footer.getByRole('timer', { name: 'Elapsed time since submission' });
    const running = page.locator('.conversations .session-running');
    if (mobile) {
      await composer.fill('synthetic');
      await composer.press('End');
      await composer.press('Enter');
      await expect(composer).toHaveValue('synthetic\n');
      expect(requests.filter(request => request.method === 'turn.submit')).toHaveLength(0);
      await page.keyboard.insertText('recovery prompt');
      await expect(composer).toHaveValue(promptText);
      await page.getByRole('button', { name: 'Send', exact: true }).click();
    } else {
      await composer.fill(promptText);
      await composer.press('Enter');
    }
    await expect(footer.getByRole('status')).toHaveText('assistant is working');
    await expect(timer).toBeVisible();
    await expect(recoveryStatus).toHaveCount(0);
    if (mobile) {
      await expect(footer.locator('.usage-metric').first()).toBeHidden();
      await expect(page.getByRole('button', { name: 'Token usage' })).toHaveAttribute('aria-expanded', 'false');
    }
    await expect(running).toHaveText('· Running');
    if (mobile) await expect(timer).toHaveText(/· [1-9]\d*s/);
    await page.locator('#chat-composer').fill('synthetic next draft');
    await expect.poll(() => submitted?.task.prompt).toBe(promptText);
    expect(submitted.recoveryId).toMatch(/^[a-f0-9-]{36}$/);
    closeRpc();
    await expect(recoveryStatus).toHaveCount(1);
    await expect(recoveryStatus.getByRole('status')).toHaveText(
      'Reconnected. The original turn is still running; following saved progress. No prompt was resent.',
    );
    await expect(running).toHaveText('· Recovering');
    await expect(footer.getByRole('status')).toHaveText('Recovering turn');
    if (mobile) await expect(timer).toHaveText(/· [1-9]\d*s/);
    await expect(page.locator('.chat-notice')).toBeHidden();
    expect(await page.locator('.messages').evaluate(element => element.lastElementChild.classList.contains('message-fake'))).toBe(true);
    expect(sockets).toBe(2);
    await expect(page.locator('.toast').filter({ hasText: 'Reconnecting to server (attempt 1/5).' })).toBeVisible();
    await expect(page.locator('.toast').filter({ hasText: 'Reconnected to server on attempt 1/5.' })).toBeVisible();
    expect(logs.some(text => text === 'Reconnecting to server (attempt 1/5).')).toBe(true);
    expect(logs.some(text => text.includes('Reconnected to server on attempt 1/5.'))).toBe(true);
    await expect(page.locator('#chat-composer')).toHaveValue('synthetic next draft');
    await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeDisabled();
    completed = true;
    if (terminal === 'succeeded') await expect(recoveryStatus).toHaveCount(0);
    else {
      await expect(recoveryStatus).toHaveCount(1);
      await expect(recoveryStatus.locator('.chat-notice')).toContainText(
        terminal === 'failed' ? 'original turn failed' : 'Turn status unavailable',
      );
      await expect(page.locator('.composer .chat-notice')).toHaveCount(0);
      expect(await page.locator('.messages').evaluate(element => element.lastElementChild.classList.contains('message-fake'))).toBe(true);
    }
    await expect(timer).toHaveCount(0);
    if (mobile) await expect(footer).toBeHidden();
    await expect(running).toHaveCount(0);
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

async function openGenerationSource(page) {
  const generations = [];
  let publishPending;
  const id = letter => `sha256:${letter.repeat(64)}`;
  const history = [
    { id: id('a'), role: 'user', content: 'Original prompt' },
    { id: id('b'), parentId: id('a'), role: 'assistant', content: 'Partial output', phase: 'Commentary' },
    { id: id('c'), parentId: id('b'), role: 'assistant', content: 'Final answer', phase: 'FinalAnswer' },
    { id: id('d'), parentId: id('c'), role: 'reasoning', content: 'Trailing reasoning' },
    { id: id('e'), parentId: id('d'), role: 'user', content: 'Later prompt' },
  ].map((message, index) => ({ agentId: message.role === 'user' ? 'user-test' : 'assistant',
    timestamp: `2026-01-01T00:00:0${index}Z`, blobIds: [], ...message }));
  const session = (id, messages) => ({ id, agentIds: ['user-test', 'assistant'], head: messages.at(-1).id,
    messageCount: messages.length, revision: 1, canContinue: true });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'generation-test', identity: { id: 'test', role: 'operator', agentIds: ['user-test'] },
        methods: ['turn.submit', 'turn.generate', 'turn.recover', 'events.subscribe', 'events.unsubscribe'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant', 'alternate'],
      });
      case 'events.subscribe': {
        const { scope, nonce } = request.params;
        const subscriptionId = `sub-${request.id}`;
        if (scope.sessionId === 'source') {
          publishPending = () => ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
            subscriptionId, streamId: 'test', nonce, sequence: 1, origin: { sessionId: 'source' },
            change: { kind: 'pending', operationId: 'turn', messages: [
              { ...history[2], id: id('f'), parentId: id('e'), content: 'Pending output' },
            ] },
          } }));
        }
        const messages = scope.sessionId === 'source' ? history : scope.sessionId === 'destination' ? [history[0]] : [];
        const sessions = scope.kind === 'inventory' ? [session('source', history)]
          : messages.length ? [session(scope.sessionId, messages)] : [];
        return reply({ subscriptionId, streamId: 'test', nonce, startSequence: 0,
          messages, sessions, pending: [], scope });
      }
      case 'events.unsubscribe': return reply({});
      case 'blobs.list': return reply([]);
      case 'turn.generate':
        generations.push(request.params);
        if (request.params.mode.kind === 'regenerate') return ws.close({ code: 1013, reason: 'Synthetic closure' });
        return; // Hold Retry/Continue pending to check the single-send guard.
      case 'turn.recover':
        expect(request.params.recoveryId).toBe(generations[0].recoveryId);
        return reply({ status: 'failed', sessionId: 'destination' });
      default: throw new Error(`Unexpected RPC: ${request.method}`);
    }
  }));
  await page.goto('/#/chat');
  await page.locator('.conversation-list button[title=source]').click();
  await page.locator('#chat-composer').fill('Source draft');
  const regenerate = page.locator('.message-assistant .message-meta').getByRole('button', { name: /^Regenerate/ });
  const resume = page.locator('.message-user .message-meta').getByRole('button', { name: /^Continue/ });
  const dialog = page.getByRole('dialog');
  const agent = dialog.getByRole('combobox', { name: 'Agent' });
  return { id, generations, regenerate, resume, dialog, agent, publishPending: () => publishPending() };
}

test('message generation requires confirmation and dismisses without changing the composer', async ({ page }) => {
  const { generations, regenerate, resume, dialog, agent } = await openGenerationSource(page);
  await expect(page.locator('.message-meta [aria-haspopup=dialog] + .message-raw-toggle + .message-read')).toHaveCount(2);
  await expect(page.locator('.composer select, .messages select')).toHaveCount(0);
  await expect(regenerate).toHaveCount(1);
  await expect(regenerate).toHaveText('↻');
  await expect(resume).toHaveCount(1);
  await selectAgent(page, 'alternate');
  await regenerate.press('Enter');
  await expect(dialog).toHaveAccessibleName('Regenerate in new conversation');
  await expect(dialog.getByRole('button', { name: 'Close' })).toBeFocused();
  await page.keyboard.press('Control+k');
  await expect(page.locator('.command-palette')).toBeHidden();
  await page.keyboard.press('Tab');
  await expect(agent).toBeFocused();
  await expect(agent).toHaveValue('assistant');
  await page.keyboard.press('Tab');
  await expect(dialog.getByRole('button', { name: 'Regenerate' })).toBeFocused();
  await agent.selectOption('alternate');
  await dialog.getByRole('button', { name: 'Close' }).click();
  await expect(regenerate).toBeFocused();
  await regenerate.click();
  await expect(agent).toHaveValue('assistant');
  await page.keyboard.press('Escape');
  await expect(regenerate).toBeFocused();
  await resume.click();
  await expect(agent).toHaveValue('alternate');
  await agent.selectOption('assistant');
  await page.mouse.click(5, 5);
  await expect(resume).toBeFocused();
  await expect(page.locator('#configured-agent')).toHaveValue('alternate');
  await expect(page.locator('#chat-composer')).toHaveValue('Source draft');
  expect(generations).toHaveLength(0);
});

test('a pending publication invalidates the open confirmation and disables generation', async ({ page }) => {
  const { generations, regenerate, resume, dialog, publishPending } = await openGenerationSource(page);
  await regenerate.click();
  await expect(dialog).toBeVisible();
  publishPending();
  await expect(dialog).toBeHidden();
  await expect(regenerate).toBeDisabled();
  await expect(resume).toBeDisabled();
  await expect(page.locator('.message').last()).toContainText('Pending output');
  await expect(page.locator('.message').last().locator('.message-generate')).toHaveCount(0);
  expect(generations).toHaveLength(0);
});

test('generation closes when the conversation or route changes', async ({ page }) => {
  const { generations, regenerate, dialog } = await openGenerationSource(page);
  await regenerate.click();
  await expect(dialog).toBeVisible();
  // Simulate an application-driven switch while the modal makes the sidebar inert to the user.
  await page.locator('#new-conversation').evaluate(button => button.click());
  await expect(dialog).toBeHidden();
  await expect(page.locator('.message')).toHaveCount(0);
  await page.locator('.conversation-list button[title=source]').click();
  await regenerate.click();
  await expect(dialog).toBeVisible();
  await page.evaluate(() => { location.hash = '/blobs'; });
  await expect(dialog).toBeHidden();
  await page.goBack();
  await expect(regenerate).toBeEnabled();
  await expect(dialog).toBeHidden();
  expect(generations).toHaveLength(0);
});

test('Continue fits a small viewport and submits the selected agent only once', async ({ page }) => {
  const { id, generations, resume, dialog, agent } = await openGenerationSource(page);
  await page.setViewportSize({ width: 320, height: 480 });
  await resume.click();
  const confirm = dialog.getByRole('button', { name: 'Continue', exact: true });
  await expect(dialog).toBeInViewport({ ratio: 1 });
  await expect(dialog.getByRole('button', { name: 'Close' })).toBeInViewport({ ratio: 1 });
  await expect(agent).toBeInViewport({ ratio: 1 });
  await expect(confirm).toBeInViewport({ ratio: 1 });
  await expect(confirm).toBeDisabled();
  await agent.selectOption('assistant');
  await confirm.evaluate(button => { button.click(); button.click(); });
  await expect(dialog).toBeHidden();
  await expect(resume).toBeDisabled();
  await expect.poll(() => generations.length).toBe(1);
  expect(generations[0]).toMatchObject({ source: 'source', agentId: 'assistant', expectedHead: id('e'),
    mode: { kind: 'continue' } });
});

test('lost Regenerate result follows the failed destination; Retry uses saved history and another agent', async ({ page }) => {
  const { id, generations, regenerate, dialog, agent } = await openGenerationSource(page);
  await regenerate.click();
  await expect(agent).toHaveValue('assistant');
  await agent.selectOption('alternate');
  await dialog.getByRole('button', { name: 'Regenerate', exact: true }).click();
  await expect(page.locator('.messages > .message-fake .chat-notice')).toContainText('original turn failed');
  await expect(page.locator('.composer .chat-notice')).toHaveCount(0);
  await expect(page.locator('.message:not(.message-fake)')).toHaveCount(1);
  await expect(page.locator('#chat-composer')).toHaveValue('');
  expect(generations).toHaveLength(1);
  expect(generations[0]).toMatchObject({ source: 'source', agentId: 'alternate', expectedHead: id('e'),
    mode: { kind: 'regenerate', answerId: id('c') } });
  const retry = page.locator('.message-user .message-meta').getByRole('button', { name: /^Retry/ });
  await retry.click();
  await expect(agent).toHaveValue('alternate');
  await agent.selectOption('assistant');
  await dialog.getByRole('button', { name: 'Retry', exact: true }).click();
  await expect(dialog).toBeHidden();
  await expect(page.locator('.chat-notice')).toBeHidden();
  await expect(page.locator('.message-meta .message-generate')).toBeDisabled();
  expect(generations).toHaveLength(2);
  expect(generations[1]).toMatchObject({ source: 'destination', agentId: 'assistant', expectedHead: id('a'),
    mode: { kind: 'continue' } });
  await page.locator('.conversation-list button[title=source]').click();
  await expect(page.locator('#chat-composer')).toHaveValue('Source draft');
});
