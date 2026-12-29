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

async function setup(page, route, { failOnce = false, speech = false, defaultTTS, interceptSpeech, pages = 2, detached = false, selectionText, turns } = {}) {
  const requests = [];
  let failed = false;
  let currentSession = { ...session };
  let turnNumber = 0;
  const subscriptions = new Map();
  const visible = messages.map(message => message.role === 'assistant' && speech && route === 'chat'
    ? { ...message, content: selectionText ?? ['**First sentence.**', 'Second sentence.', 'Third sentence.'].slice(0, pages).join(' ') }
    : message);
  await page.setViewportSize({ width: 1200, height: 900 });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    requests.push(request);
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': {
        if (turns) turns.disconnect = () => ws.close({ code: 1001, reason: 'Synthetic disconnect' });
        return reply({
          serverInstanceId: 'raw-test', identity: { id: 'test', role: 'operator', agentIds: ['web-user-test', 'user-test'] },
          methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read', 'speech.synthesize', 'agents.invoke', 'blobs.read', ...(turns ? ['turn.submit'] : [])],
          defaultTTS,
          speech: speech ? [
            { voiceId: 'local-voice-0', model: 'piper', voice: 'lessac' },
            { voiceId: 'local-voice-1', model: 'kokoro', voice: 'af_heart' },
            { voiceId: 'local-voice-2', model: 'kokoro', voice: 'am_adam' },
          ] : [],
          notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
        });
      }
      case 'speech.synthesize': {
        if (!speech) throw new Error('Unexpected speech synthesis');
        const respond = (wavBase64 = 'UklGRiYAAABXQVZFZm10IBAAAAABAAEAIi4AAERcAAACABAAZGF0YQIAAAAAAA==') => reply({ wavBase64 });
        const reject = (code = -32001) => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id,
          error: { code, message: 'Speech service busy' } }));
        return interceptSpeech ? interceptSpeech(respond, reject, request.params.text) : respond();
      }
      case 'agents.invoke': case 'blobs.read': case 'blobs.upload':
        throw new Error(`Playback must never persist or download: ${request.method}`);
      case 'turn.submit': {
        expect(request.params.target).toEqual({ kind: 'existing', sessionId: session.id });
        turns.finish = (text = '**New reply.**', success = true) => {
          const prompt = { ...visible[0], id: id(String(turnNumber++)), parentId: currentSession.head,
            content: request.params.task.prompt };
          const answer = { ...visible.at(-1), id: id(String(turnNumber++)), parentId: prompt.id, content: text };
          visible.push(prompt, answer);
          currentSession = { ...currentSession, head: answer.id, revision: currentSession.revision + 1,
            messageCount: visible.length };
          for (const [subscriptionId, subscription] of subscriptions) {
            if (subscription.scope.kind !== 'session') continue;
            ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
              subscriptionId, streamId: 'test', nonce: subscription.nonce, sequence: ++subscription.sequence,
              origin: { sessionId: session.id }, change: { kind: 'confirmed', operationId: `turn-${turnNumber}`,
                messages: [prompt, answer], sessions: [currentSession] },
            } }));
          }
          reply(success
            ? { status: 'succeeded', session: currentSession, result: { agentId: 'assistant', text } }
            : { status: 'failed', acceptance: 'accepted', session: currentSession,
              error: { code: 'synthetic', message: 'Synthetic turn failure' } });
        };
        return;
      }
      case 'sessions.list': return reply(detached ? [] : [currentSession]);
      case 'events.subscribe': {
        const subscriptionId = `sub-${request.id}`;
        subscriptions.set(subscriptionId, { ...request.params, sequence: 0 });
        return reply({
          subscriptionId, streamId: 'test', nonce: request.params.nonce, startSequence: 0,
          messages: request.params.scope.kind === 'inventory' ? [] : visible.map(({ content, ...header }) => header),
          sessions: detached ? [] : [currentSession], pending: [], scope: request.params.scope,
        });
      }
      case 'events.unsubscribe': subscriptions.delete(request.params.subscriptionId); return reply({});
      case 'messages.read': {
        if (failOnce && request.params.id === id('b') && !failed) {
          failed = true;
          return ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id,
            error: { code: -32603, message: 'Synthetic read failure' } }));
        }
        const message = visible.find(value => value.id === request.params.id);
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

async function sendReply(page, turns, text = '**New reply.**', success = true) {
  turns.finish = null;
  await page.locator('#chat-composer').fill('Synthetic prompt');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect.poll(() => typeof turns.finish).toBe('function');
  turns.finish(text, success);
  await expect(page.locator('.chat-main .message-assistant').last()).toContainText(text.replaceAll('**', ''));
}

async function automaticSpeech(page, options = {}) {
  await page.addInitScript(() => {
    window.spoken = 0;
    window.plays = 0;
    Object.defineProperty(window, 'speechSynthesis', { value: {
      speak() { window.spoken++; }, cancel() {},
    } });
    HTMLMediaElement.prototype.play = function () {
      window.plays++;
      window.clip = this;
      this.dispatchEvent(new Event('playing'));
      return Promise.resolve();
    };
    localStorage.setItem('yallmo.chat.autoRead', 'true');
  });
  const turns = {};
  const requests = await setup(page, 'chat', { speech: true, turns, ...options });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Configured agent').selectOption('assistant');
  if (!options.defaultTTS) await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  return { turns, requests, calls: () => requests.filter(r => r.method === 'speech.synthesize') };
}

test('Read aloud uses the configured default for manual Read and Auto-read without selecting a voice', async ({ page }) => {
  const { turns, calls } = await automaticSpeech(page, {
    pages: 1, defaultTTS: { voiceId: 'local-voice-1', autoRead: true },
  });
  await expect(page.getByLabel('Assistant voice').locator('option:checked')).toHaveText('Local · Kokoro · af_heart (default)');
  await expect(page.locator('#auto-read')).toHaveAttribute('aria-pressed', 'true');
  expect(calls()).toHaveLength(0);
  const read = page.locator('.chat-main .message-assistant .message-read').last();
  await read.click();
  await expect.poll(() => calls().map(r => r.params)).toEqual([{ voiceId: 'local-voice-1', text: 'First sentence.' }]);
  await read.click();
  await sendReply(page, turns);
  await expect.poll(() => calls().map(r => r.params.voiceId)).toEqual(['local-voice-1', 'local-voice-1']);
  expect(await page.evaluate(() => window.spoken)).toBe(0);
});

test('Read aloud keeps the configured voice when Auto-read is off and allows a manual override', async ({ page }) => {
  const { calls } = await automaticSpeech(page, {
    pages: 1, defaultTTS: { voiceId: 'local-voice-1', autoRead: false },
  });
  await expect(page.locator('#auto-read')).toHaveAttribute('aria-pressed', 'false');
  const read = page.locator('.chat-main .message-assistant .message-read').last();
  await read.click();
  await expect.poll(() => calls().map(r => r.params.voiceId)).toEqual(['local-voice-1']);
  const voice = page.getByLabel('Assistant voice');
  await voice.selectOption('local-local-voice-0');
  await read.click();
  await expect.poll(() => calls().map(r => r.params.voiceId)).toEqual(['local-voice-1', 'local-voice-0']);
  await expect(voice.locator('option[value="local-local-voice-1"]')).toContainText('(default)');
});

test('Local Auto-read needs fresh opt-in and reads only new completed replies with message Stop ownership', async ({ page }) => {
  const { turns, requests, calls } = await automaticSpeech(page);
  const autoRead = page.locator('#auto-read');
  const status = page.locator('.read-aloud-status');
  await expect(autoRead).toBeEnabled();
  await expect(autoRead).toHaveAttribute('aria-pressed', 'false');
  expect(calls()).toHaveLength(0); // Restored browser consent cannot send history to a local service.
  await sendReply(page, turns, 'Reply before opting in.');
  expect(calls()).toHaveLength(0);
  await autoRead.click();
  await expect(autoRead).toHaveAttribute('aria-pressed', 'true');
  expect(calls()).toHaveLength(0); // Enabling never replays the last reply.
  turns.finish = null;
  await page.locator('#chat-composer').fill('Next synthetic prompt');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await expect.poll(() => typeof turns.finish).toBe('function');
  expect(calls()).toHaveLength(0); // Pending generations are not speech.
  await page.locator('#chat-composer').focus();
  turns.finish('**New reply.** Second sentence.');
  await expect(status).toContainText('Reading 1 of 2 (2)');
  await expect(page.locator('#chat-composer')).toBeFocused();
  expect(await spokenSentence(page)).toEqual(['New reply.']);
  await expect.poll(() => calls().length).toBe(2);
  expect(calls().map(r => r.params)).toEqual([
    { voiceId: 'local-voice-0', text: 'New reply.' },
    { voiceId: 'local-voice-0', text: 'Second sentence.' },
  ]);
  const read = page.locator('.chat-main .message-assistant').last().locator('.message-read');
  await expect(read).toHaveText('■ Stop');
  await read.click();
  await expect(status).toContainText('Stopped');
  expect(await spokenSentence(page)).toEqual([]);
  await expect(read).toHaveText('🔊 Read');
  await expect(autoRead).toHaveAttribute('aria-pressed', 'true');
  expect(await page.evaluate(() => window.spoken)).toBe(0);
  expect(requests.filter(r => ['agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
});

test('Local Auto-read consent resets on every voice change and leaves the saved browser preference alone', async ({ page }) => {
  const { turns, calls } = await automaticSpeech(page);
  const autoRead = page.locator('#auto-read');
  const voice = page.getByLabel('Assistant voice');
  await autoRead.click();
  await expect(autoRead).toHaveAttribute('aria-pressed', 'true');
  await voice.selectOption({ label: 'Local · Kokoro · af_heart' });
  await expect(autoRead).toHaveAttribute('aria-pressed', 'false');
  await autoRead.click();
  await voice.selectOption({ label: 'Local · Piper · lessac' });
  await expect(autoRead).toHaveAttribute('aria-pressed', 'false');
  await autoRead.click();
  await autoRead.click();
  expect(await page.evaluate(() => localStorage.getItem('yallmo.chat.autoRead'))).toBe('true');
  await voice.selectOption('browser');
  await expect(autoRead).toHaveAttribute('aria-pressed', 'true');
  await autoRead.click();
  expect(await page.evaluate(() => localStorage.getItem('yallmo.chat.autoRead'))).toBe('false');
  await voice.selectOption({ label: 'Local · Kokoro · am_adam' });
  await autoRead.click();
  expect(await page.evaluate(() => localStorage.getItem('yallmo.chat.autoRead'))).toBe('false');
  expect(calls()).toHaveLength(0);
  await sendReply(page, turns, 'Kokoro reply.');
  await expect.poll(() => calls().map(r => r.params.voiceId)).toEqual(['local-voice-2']);
});

test('Local Auto-read consent is cleared by disconnect and is not restored after reconnect', async ({ page }) => {
  const { turns, calls } = await automaticSpeech(page);
  const autoRead = page.locator('#auto-read');
  await autoRead.click();
  await expect(autoRead).toHaveAttribute('aria-pressed', 'true');
  turns.disconnect();
  await expect(autoRead).toHaveAttribute('aria-pressed', 'false');
  await expect(page.getByLabel('Assistant voice')).toHaveValue('local-local-voice-0');
  await expect(autoRead).toBeEnabled(); // Automatic reconnection has advertised the voice again.
  await sendReply(page, turns, 'Reply after reconnect.');
  expect(calls()).toHaveLength(0);
  await autoRead.click();
  await sendReply(page, turns, 'Freshly opted in.');
  await expect.poll(() => calls().length).toBe(1);
});

test('Local Auto-read works without browser speech and a blocked clip exposes Play without re-synthesis', async ({ page }) => {
  const { turns, calls } = await automaticSpeech(page, { pages: 1 });
  await page.evaluate(() => {
    window.SpeechSynthesisUtterance = undefined;
    HTMLMediaElement.prototype.play = function () {
      window.clip = this;
      return Promise.reject(new DOMException('Gesture required', 'NotAllowedError'));
    };
  });
  const autoRead = page.locator('#auto-read');
  await expect(autoRead).toBeEnabled();
  await autoRead.click();
  await sendReply(page, turns);
  const status = page.locator('.read-aloud-status');
  await expect(status).toContainText('Ready · New reply');
  expect(calls()).toHaveLength(1);
  await page.evaluate(() => {
    HTMLMediaElement.prototype.play = function () {
      window.clip = this;
      this.dispatchEvent(new Event('playing'));
      return Promise.resolve();
    };
  });
  await status.getByRole('button', { name: 'Play', exact: true }).click();
  await expect(status).toContainText('Reading 1 of 1 (1)');
  expect(calls()).toHaveLength(1);
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(status).toContainText('Stopped');
  await status.getByRole('button', { name: 'Play from beginning' }).click();
  await expect(status).toContainText('Reading 1 of 1 (1)');
  expect(calls()).toHaveLength(1);
});

for (const action of ['disable', 'voice', 'chat', 'leave']) {
  test(`Local Auto-read ${action} during synthesis discards the late reply`, async ({ page }) => {
    let finishSpeech;
    const { turns, calls } = await automaticSpeech(page, { interceptSpeech(respond) { finishSpeech = respond; } });
    await page.locator('#auto-read').click();
    await sendReply(page, turns);
    await expect.poll(() => calls().length).toBe(1);
    await expect(page.locator('.read-aloud-status')).toContainText('Preparing 1');
    if (action === 'disable') await page.locator('#auto-read').click();
    else if (action === 'voice') await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Kokoro · af_heart' });
    else if (action === 'chat') await page.getByRole('button', { name: 'New conversation', exact: true }).click();
    else await page.evaluate(() => { location.hash = '#/graph'; });
    await expect(page.locator('.read-aloud-status')).toBeHidden();
    finishSpeech();
    await page.waitForTimeout(100);
    expect(await page.evaluate(() => window.plays)).toBe(0);
    expect(await page.evaluate(() => window.spoken)).toBe(0);
    expect(calls()).toHaveLength(1);
  });
}

for (const destination of ['hidden', 'another view']) {
  test(`Local Auto-read skips a reply completed in ${destination} and never replays it on return`, async ({ page }) => {
    const { turns, calls } = await automaticSpeech(page);
    await page.locator('#auto-read').click();
    await page.locator('#chat-composer').fill('Finish while away');
    await page.getByRole('button', { name: 'Send', exact: true }).click();
    await expect.poll(() => typeof turns.finish).toBe('function');
    if (destination === 'hidden') await page.evaluate(() => {
      Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'hidden' });
      document.dispatchEvent(new Event('visibilitychange'));
    });
    else await page.evaluate(() => { location.hash = '#/graph'; });
    turns.finish('Reply while away.');
    await page.waitForTimeout(100);
    expect(calls()).toHaveLength(0);
    await page.evaluate(() => {
      Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'visible' });
      document.dispatchEvent(new Event('visibilitychange'));
      location.hash = '#/chat';
    });
    await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
    await expect(page.locator('.chat-main .message-assistant').last()).toContainText('Reply while away.');
    expect(calls()).toHaveLength(0);
    expect(await page.evaluate(() => window.plays)).toBe(0);
  });
}

test('Local Auto-read ignores failed replies and empty audio-only outcomes, and never falls back on synthesis failure', async ({ page }) => {
  const { turns, calls } = await automaticSpeech(page, { interceptSpeech(respond, reject) { reject(); } });
  await page.locator('#auto-read').click();
  await sendReply(page, turns, 'Partial failed reply', false);
  expect(calls()).toHaveLength(0);
  await page.getByRole('button', { name: 'Reload history', exact: true }).click();
  await sendReply(page, turns, '');
  expect(calls()).toHaveLength(0);
  await sendReply(page, turns, 'Service will fail.');
  await expect(page.getByText('Speech service busy', { exact: true })).toBeVisible();
  await expect(page.locator('.read-aloud-status')).toBeHidden();
  expect(calls()).toHaveLength(1);
  expect(await page.evaluate(() => window.spoken)).toBe(0);
});

test('Read aloud precedes Live dictation and stops the message during preparation or playback', async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(window, 'speechSynthesis', { value: {
      paused: false,
      speak(utterance) { window.currentSpeech = utterance; },
      pause() { this.paused = true; },
      resume() { this.paused = false; },
      cancel() { window.currentSpeech = null; },
    } });
  });
  await setup(page, 'chat');
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  const panel = page.locator('.read-aloud');
  await expect(panel.getByRole('heading', { name: 'Read aloud' })).toBeVisible();
  await expect(page.locator('.read-aloud + .live-voice-controls')).toHaveCount(1);
  const status = panel.locator('.read-aloud-status');
  const read = page.locator('.chat-main .message-assistant .message-read');
  await expect(status).toBeHidden();
  await read.click();
  await expect(status).toContainText('Preparing');
  expect(await spokenSentence(page)).toEqual([]);
  expect(await page.evaluate(() => window.currentSpeech.text)).toBe('Heading\nbold and link.');
  await expect(read).toHaveText('■ Stop');
  await status.getByRole('button', { name: 'Stop reading aloud' }).click();
  await expect(status).toContainText('Stopped');
  expect(await page.evaluate(() => window.currentSpeech)).toBeNull();
  const play = status.getByRole('button', { name: 'Play from beginning' });
  await expect(play).toBeFocused();
  await play.click();
  expect(await page.evaluate(() => window.currentSpeech.text)).toBe('Heading\nbold and link.');
  await page.evaluate(() => window.currentSpeech.onstart(new Event('start')));
  await expect(status).toContainText('Reading');
  const previous = status.getByRole('button', { name: 'Previous clip' });
  await expect(previous).toBeDisabled();
  await status.getByRole('button', { name: 'Pause reading aloud' }).click();
  expect(await page.evaluate(() => speechSynthesis.paused)).toBe(true);
  expect(await spokenSentence(page)).toEqual(['Heading bold and link']);
  await status.getByRole('button', { name: 'Resume reading aloud' }).press('Space');
  expect(await page.evaluate(() => speechSynthesis.paused)).toBe(false);
  await status.getByRole('button', { name: 'Next clip' }).click();
  expect(await page.evaluate(() => window.currentSpeech.text)).toBe('Code block.');
  await page.evaluate(() => window.currentSpeech.onstart(new Event('start')));
  expect(await spokenSentence(page)).toEqual([]);
  await previous.click();
  expect(await page.evaluate(() => window.currentSpeech.text)).toBe('Heading\nbold and link.');
  await read.click();
  await expect(status).toContainText('Stopped');
  expect(await page.evaluate(() => window.currentSpeech)).toBeNull();
});

test('Browser speech keeps reading in a hidden tab and restarts at the first utterance after completion', async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(window, 'speechSynthesis', { value: {
      speak(utterance) { window.currentSpeech = utterance; utterance.onstart(new Event('start')); },
      cancel() { window.currentSpeech = null; },
    } });
  });
  await setup(page, 'chat', { speech: true });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.locator('.message-assistant .message-read').click();
  const status = page.locator('.read-aloud-status');
  await expect(status).toContainText('Reading 1 of 2');
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'hidden' });
    document.dispatchEvent(new Event('visibilitychange'));
    window.currentSpeech.onend(new Event('end'));
  });
  await expect(status).toContainText('Reading 2 of 2');
  const raw = page.locator('.message-assistant .message-raw-toggle');
  await raw.click();
  expect(await spokenSentence(page)).toEqual(['Second sentence.']);
  await raw.click();
  expect(await spokenSentence(page)).toEqual(['Second sentence.']);
  await page.evaluate(() => {
    window.currentSpeech.onend(new Event('end'));
    delete document.visibilityState;
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await expect(status).toContainText('Stopped');
  await status.getByRole('button', { name: 'Play from beginning' }).click();
  expect(await page.evaluate(() => window.currentSpeech.text)).toBe('First sentence.');
});

function spokenSentence(page) {
  return page.evaluate(() => Array.from(CSS.highlights.get('spoken-sentence') ?? [], range =>
    range.toString().replace(/\s+/g, ' ')));
}

test('Local Read highlights the correct occurrence across inline Markdown, navigation and completion', async ({ page }) => {
  await automaticSpeech(page, { selectionText: 'Read **this** [twice](https://example.com). Read this twice.' });
  const card = page.locator('.chat-main .message-assistant');
  const status = page.locator('.read-aloud-status');
  const isFirstOccurrence = () => page.evaluate(() => {
    const [range] = CSS.highlights.get('spoken-sentence');
    return range.startContainer === document.querySelector('.message-assistant .markdown-view p').firstChild;
  });
  await card.locator('.message-read').click();
  await expect(status).toContainText('Reading 1 of 2 (2)');
  expect(await spokenSentence(page)).toEqual(['Read this twice.']);
  expect(await isFirstOccurrence()).toBe(true);
  await status.getByRole('button', { name: 'Next clip' }).click();
  await expect(status).toContainText('Reading 2 of 2 (2)');
  expect(await spokenSentence(page)).toEqual(['Read this twice.']);
  expect(await isFirstOccurrence()).toBe(false);
  await status.getByRole('button', { name: 'Previous clip' }).click();
  await expect(status).toContainText('Reading 1 of 2 (2)');
  expect(await isFirstOccurrence()).toBe(true);
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(status).toContainText('Reading 2 of 2 (2)');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  expect(await spokenSentence(page)).toEqual([]);
});

async function trackLocalClips(page) {
  await page.addInitScript(() => {
    window.plays = 0;
    window.urls = new Set();
    const create = URL.createObjectURL, revoke = URL.revokeObjectURL;
    URL.createObjectURL = blob => {
      const url = create(blob);
      if (blob.type === 'audio/wav') window.urls.add(url);
      return url;
    };
    URL.revokeObjectURL = url => { window.urls.delete(url); revoke(url); };
    HTMLMediaElement.prototype.play = function () {
      window.plays++;
      window.clip = this;
      this.dispatchEvent(new Event('playing'));
      return Promise.resolve();
    };
    localStorage.setItem('yallmo.chat.autoRead', 'true');
  });
}

for (const voice of ['browser', 'local']) {
  test(`Media Session controls the active ${voice} read with the settings drawer closed`, async ({ page }) => {
    await trackLocalClips(page);
    await page.addInitScript(() => {
      window.mediaHandlers = {};
      window.mediaSessionFixture = {
        metadata: null, playbackState: 'none',
        setActionHandler(action, handler) {
          if (handler) window.mediaHandlers[action] = handler;
          else delete window.mediaHandlers[action];
        },
      };
      Object.defineProperty(navigator, 'mediaSession', { value: window.mediaSessionFixture });
      Object.defineProperty(window, 'speechSynthesis', { value: {
        paused: false,
        speak(utterance) { window.currentSpeech = utterance; utterance.onstart(new Event('start')); },
        pause() { this.paused = true; }, resume() { this.paused = false; },
        cancel() { window.currentSpeech = null; },
      } });
    });
    const requests = await setup(page, 'chat', { speech: true });
    await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
    if (voice === 'local') await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
    await page.locator('.message-assistant .message-read').click();
    await expect.poll(() => page.evaluate(() => navigator.mediaSession.playbackState)).toBe('playing');
    expect(await page.evaluate(() => ({
      artist: navigator.mediaSession.metadata.artist, album: navigator.mediaSession.metadata.album,
      actions: Object.keys(window.mediaHandlers).sort(),
    }))).toEqual({ artist: 'Yallmo', album: 'Read aloud · Clip 1 of 2', actions: ['nexttrack', 'pause', 'play', 'stop'] });
    // Native controls do not depend on sidebar visibility or keyboard focus.
    await page.setViewportSize({ width: 700, height: 900 });
    await expect(page.locator('#settings-drawer')).toBeHidden();
    await page.evaluate(() => { window.mediaHandlers.pause(); window.mediaHandlers.pause(); });
    expect(await page.evaluate(() => navigator.mediaSession.playbackState)).toBe('paused');
    await page.evaluate(() => window.mediaHandlers.nexttrack());
    expect(await page.evaluate(() => navigator.mediaSession.metadata.album)).toBe('Read aloud · Clip 2 of 2');
    expect(await page.evaluate(() => Object.keys(window.mediaHandlers).sort())).toEqual(['pause', 'play', 'previoustrack', 'stop']);
    await page.evaluate(() => { window.mediaHandlers.play(); window.mediaHandlers.play(); });
    await expect.poll(() => page.evaluate(() => navigator.mediaSession.playbackState)).toBe('playing');
    await page.evaluate(() => window.mediaHandlers.previoustrack());
    await expect.poll(() => page.evaluate(() => navigator.mediaSession.metadata.album)).toBe('Read aloud · Clip 1 of 2');
    await page.evaluate(() => {
      window.staleMediaPlay = window.mediaHandlers.play;
      window.mediaHandlers.stop();
      window.staleMediaPlay();
    });
    expect(await page.evaluate(() => ({
      state: navigator.mediaSession.playbackState, metadata: navigator.mediaSession.metadata,
      actions: Object.keys(window.mediaHandlers), urls: window.urls.size,
    }))).toEqual({ state: 'none', metadata: null, actions: [], urls: 0 });
    if (voice === 'local') expect(requests.filter(r => r.method === 'speech.synthesize')).toHaveLength(2);
    else expect(await page.evaluate(() => window.currentSpeech)).toBeNull();
  });
}

test('Local Read starts immediately, synthesizes sequentially ahead and releases buffered clips on Stop', async ({ page }) => {
  await trackLocalClips(page);
  let second, fourth;
  const selectionText = '**First sentence.** Second sentence. Third sentence. Fourth sentence.';
  const requests = await setup(page, 'chat', { speech: true, selectionText, interceptSpeech(respond, _reject, text) {
    if (text === 'Second sentence.') second = respond;
    else if (text === 'Fourth sentence.') fourth = respond;
    else respond();
  } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  const panel = page.locator('.read-aloud');
  const voice = panel.getByRole('combobox', { name: 'Assistant voice' });
  await expect(panel.getByText('Assistant voice', { exact: true })).toHaveCount(0);
  await expect(panel).not.toContainText('Voice: Browser default. Auto-read preference is saved in this browser.');
  await expect(panel.locator('#auto-read-description')).toHaveCount(0);
  await expect(panel.locator('#auto-read')).not.toHaveAttribute('aria-describedby', 'auto-read-description');
  await expect(voice).toHaveValue('browser');
  await expect(voice.locator('option:not([hidden])')).toHaveText([
    'Browser default', 'Local · Piper · lessac', 'Local · Kokoro · af_heart', 'Local · Kokoro · am_adam',
  ]);
  await voice.selectOption({ label: 'Local · Piper · lessac' });
  await expect(page.locator('#auto-read')).toBeEnabled();
  await expect(page.locator('#auto-read')).toHaveAttribute('aria-pressed', 'false');
  await expect(page.locator('.message-user .message-read')).toHaveText('🔊 Read');
  const calls = () => requests.filter(r => r.method === 'speech.synthesize');
  expect(calls()).toHaveLength(0);
  const lookups = () => requests.filter(r => ['messages.read', 'sessions.get', 'sessions.state', 'messages.ancestors'].includes(r.method)).length;
  const beforeRead = lookups();
  await page.locator('.message-assistant .message-read').click();
  const status = page.locator('.read-aloud-status');
  await expect(status).toContainText('Reading');
  await expect.poll(() => typeof second).toBe('function');
  await expect(status.locator('span')).toHaveText('Reading 1 of 1 (4) Preparing 2');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('playing')));
  expect(await page.evaluate(() => [window.plays, window.urls.size])).toEqual([1, 1]);
  expect(calls()).toHaveLength(2);
  second();
  await expect.poll(() => page.evaluate(() => window.urls.size)).toBe(3);
  expect(await page.evaluate(() => window.plays)).toBe(1);
  await expect.poll(() => typeof fourth).toBe('function');
  await expect(status.locator('span')).toHaveText('Reading 1 of 3 (4) Preparing 4');
  expect(calls()).toHaveLength(4);
  expect(calls()[0].params).toEqual({ voiceId: 'local-voice-0', text: 'First sentence.' });
  expect(calls()[1].params.text).toBe('Second sentence.');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect.poll(() => page.evaluate(() => window.urls.size)).toBe(2);
  expect(await page.evaluate(() => window.plays)).toBe(2);
  expect(calls()[2].params.text).toBe('Third sentence.');
  await expect(status.locator('span')).toHaveText('Reading 2 of 3 (4) Preparing 4');
  fourth();
  await expect(status.locator('span')).toHaveText('Reading 2 of 4 (4)');
  expect(lookups()).toBe(beforeRead);
  expect(requests.filter(r => ['agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
  await expect(status).toContainText('Reading');
  await status.getByRole('button', { name: 'Stop reading aloud' }).click();
  await expect(status).toContainText('Stopped');
  expect(await page.evaluate(() => window.clip.hasAttribute('src'))).toBe(false);
  expect(await page.evaluate(() => window.urls.size)).toBe(0);
  for (const role of ['user', 'tool_result']) {
    const card = page.locator('.chat-main .message').filter({ has: page.locator('.role', { hasText: role }) });
    if (role === 'tool_result') await card.locator('.role').click();
    const read = card.locator('.message-read');
    await read.click();
    await expect(status).toContainText('Reading');
    expect(calls().at(-1).params.text).toContain(role === 'user' ? 'Question' : 'literal');
    await read.click();
  }
  await voice.selectOption('browser');
  await expect(page.locator('#auto-read')).toHaveAttribute('aria-pressed', 'true');
});

test('Sidebar transport pauses, skips buffered clips, goes back and releases audio on Stop', async ({ page }) => {
  await trackLocalClips(page);
  const requests = await setup(page, 'chat', { speech: true });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  await page.locator('.message-assistant .message-read').click();
  const status = page.locator('.settings-drawer .read-aloud-status');
  const previous = status.getByRole('button', { name: 'Previous clip' });
  const next = status.getByRole('button', { name: 'Next clip' });
  await expect(status).toContainText('Reading 1 of 2 (2)');
  await expect(previous).toBeDisabled();
  await page.evaluate(() => {
    window.firstClip = window.clip;
    window.clip.onpause = () => { window.didPause = true; };
    window.clip.pause = () => window.clip.dispatchEvent(new Event('pause'));
  });
  await status.getByRole('button', { name: 'Pause reading aloud' }).click();
  await expect(status).toContainText('Paused 1 of 2');
  expect(await page.evaluate(() => window.didPause)).toBe(true);
  await status.getByRole('button', { name: 'Resume reading aloud' }).click();
  expect(await page.evaluate(() => window.firstClip === window.clip && window.plays === 2)).toBe(true);
  await next.click();
  await expect(status).toContainText('Reading 2 of 2 (2)');
  await expect(next).toBeDisabled();
  expect(requests.filter(r => r.method === 'speech.synthesize')).toHaveLength(2);
  await status.getByRole('button', { name: 'Pause reading aloud' }).click();
  await previous.click();
  await expect(status).toContainText('Paused 1 of 2');
  await expect.poll(() => page.evaluate(() => window.urls.size)).toBe(1);
  expect(await page.evaluate(() => window.plays)).toBe(3);
  await status.getByRole('button', { name: 'Resume reading aloud' }).click();
  await expect(status).toContainText('Reading 1 of 2 (2)');
  expect(requests.filter(r => r.method === 'speech.synthesize')).toHaveLength(2);
  await status.getByRole('button', { name: 'Stop reading aloud' }).click();
  await expect(status).toContainText('Stopped');
  expect(await page.evaluate(() => window.urls.size)).toBe(0);
  await status.getByRole('button', { name: 'Play from beginning' }).click();
  await expect(status).toContainText('Reading 1 of 2 (2)');
  expect(requests.filter(r => r.method === 'speech.synthesize')).toHaveLength(2);
});

test('A hidden tab continues through the last clip and Play restarts the cached message', async ({ page }) => {
  const { calls } = await automaticSpeech(page);
  const read = page.locator('.message-assistant .message-read');
  const status = page.locator('.read-aloud-status');
  await read.click();
  await expect(status).toContainText('Reading 1 of 2 (2)');
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'hidden' });
    document.dispatchEvent(new Event('visibilitychange'));
    window.clip.dispatchEvent(new Event('ended'));
  });
  await expect(status).toContainText('Reading 2 of 2 (2)');
  await page.evaluate(() => {
    delete document.visibilityState;
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await expect(status).toContainText('Reading 2 of 2 (2)');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(read).toHaveText('🔊 Read');
  await expect(status).toContainText('Stopped');
  for (const name of ['Previous clip', 'Next clip', 'Stop reading aloud']) {
    await expect(status.getByRole('button', { name })).toBeDisabled();
  }
  await status.getByRole('button', { name: 'Play from beginning' }).press('Enter');
  await expect(status).toContainText('Reading 1 of 2 (2)');
  expect(await page.evaluate(() => window.plays)).toBe(3);
  expect(calls()).toHaveLength(2);
});

test('Back uses cached clips immediately while a later request is still in flight', async ({ page }) => {
  let third;
  const { calls } = await automaticSpeech(page, { pages: 3, interceptSpeech(respond, _reject, text) {
    if (text === 'Third sentence.') third = respond;
    else respond();
  } });
  await page.locator('.message-assistant .message-read').click();
  const status = page.locator('.read-aloud-status');
  await expect.poll(() => typeof third).toBe('function');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(status).toContainText('Reading 2 of 2 (3)');
  await status.getByRole('button', { name: 'Previous clip' }).click();
  await expect(status).toContainText('Reading 1 of 2 (3)');
  expect(await page.evaluate(() => window.plays)).toBe(3);
  third();
  await expect(status).toContainText('Reading 1 of 3 (3)');
  expect(calls()).toHaveLength(3);
});

test('Completed local audio is reusable only for the current message and voice', async ({ page }) => {
  const { calls } = await automaticSpeech(page, { pages: 1 });
  const assistant = page.locator('.message-assistant .message-read');
  const user = page.locator('.message-user .message-read');
  const status = page.locator('.read-aloud-status');
  async function play(button, count) {
    await button.click();
    await expect(status).toContainText('Reading');
    expect(calls()).toHaveLength(count);
    await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
    await expect(status).toContainText('Stopped');
  }
  await play(assistant, 1);
  await play(assistant, 1);
  await play(user, 2);
  await play(assistant, 3);
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Kokoro · af_heart' });
  await play(assistant, 4);
  expect(calls().at(-1).params.voiceId).toBe('local-voice-1');
});

test('Seeking during synthesis drops stale audio without starting a second concurrent request', async ({ page }) => {
  let first;
  const { calls } = await automaticSpeech(page, { pages: 3, interceptSpeech(respond) {
    if (!first) first = respond;
    else respond();
  } });
  await page.locator('.message-assistant .message-read').click();
  await expect.poll(() => typeof first).toBe('function');
  const status = page.locator('.read-aloud-status');
  await status.getByRole('button', { name: 'Next clip' }).click();
  await expect(status).toContainText('Preparing 2');
  expect(calls()).toHaveLength(1);
  first();
  await expect(status).toContainText('Reading 2 of 3 (3)');
  expect(await page.evaluate(() => window.plays)).toBe(1);
  expect(calls().map(r => r.params.text)).toEqual(['First sentence.', 'Second sentence.', 'Third sentence.']);
  await status.getByRole('button', { name: 'Stop reading aloud' }).click();
});

test('Local Read reserves 90 seconds before each request and refills when a clip leaves the buffer', async ({ page }) => {
  await trackLocalClips(page);
  // 45 seconds of mono PCM16 at 4 kHz fits the 512 KiB RPC limit.
  const wav = Buffer.alloc(44 + 45 * 4000 * 2);
  Buffer.from('UklGRiYAAABXQVZFZm10IBAAAAABAAEAIi4AAERcAAACABAAZGF0YQIAAAAAAA==', 'base64').copy(wav);
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.writeUInt32LE(4000, 24);
  wav.writeUInt32LE(8000, 28);
  wav.writeUInt32LE(wav.length - 44, 40);
  const audio = wav.toString('base64');
  const sentences = ['First.', 'Second.', 'Third.', 'Fourth.', 'Fifth.', 'Sixth.'];
  const accepted = [];
  await setup(page, 'chat', { speech: true, selectionText: sentences.join(' '), interceptSpeech(respond, _reject, text) {
    accepted.push(text);
    respond(audio);
  } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  const read = page.locator('.message-assistant .message-read');
  await read.click();
  // One playing plus 135 s pending. A fourth queued response could exceed 180 s.
  await expect.poll(() => page.evaluate(() => window.urls.size)).toBe(4);
  expect(await page.evaluate(() => window.plays)).toBe(1);
  expect(accepted).toEqual(sentences.slice(0, 4));
  await expect(page.locator('.read-aloud-status span')).toHaveText('Reading 1 of 4 (6)');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect.poll(() => page.evaluate(() => window.urls.size)).toBe(4);
  expect(await page.evaluate(() => window.plays)).toBe(2);
  expect(accepted).toEqual(sentences.slice(0, 5));
  await read.click();
  expect(await page.evaluate(() => window.urls.size)).toBe(0);
});

test('A later synthesis failure waits for all earlier buffered clips to finish', async ({ page }) => {
  await trackLocalClips(page);
  let failed = false;
  await setup(page, 'chat', { speech: true, pages: 3, interceptSpeech(respond, reject, text) {
    if (text === 'Third sentence.') { failed = true; reject(); }
    else respond();
  } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  await page.locator('.message-assistant .message-read').click();
  await expect.poll(() => failed).toBe(true);
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  expect(await page.evaluate(() => window.plays)).toBe(2);
  await expect(page.locator('.read-aloud-status')).toContainText('Reading');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(page.getByText('Speech service busy', { exact: true })).toBeVisible();
  expect(await page.evaluate(() => window.urls.size)).toBe(0);
});

test('Kokoro handles both pages and switching to Piper stops the current read', async ({ page }) => {
  await page.addInitScript(() => {
    HTMLMediaElement.prototype.play = function () {
      this.dispatchEvent(new Event('playing'));
      return Promise.resolve();
    };
  });
  const requests = await setup(page, 'chat', { speech: true });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  const voice = page.getByLabel('Assistant voice');
  await voice.selectOption({ label: 'Local · Kokoro · af_heart' });
  const read = page.locator('.message-assistant .message-read');
  const recipients = () => requests.filter(r => r.method === 'speech.synthesize').map(r => r.params.voiceId);
  await read.click();
  await expect.poll(recipients).toEqual(['local-voice-1', 'local-voice-1']);
  await voice.selectOption({ label: 'Local · Piper · lessac' });
  await expect(read).toHaveText('🔊 Read');
  await read.click();
  await expect.poll(recipients).toEqual(['local-voice-1', 'local-voice-1', 'local-voice-0', 'local-voice-0']);
  await read.click();
});

test('Local speech can resume a blocked clip without re-synthesis and play native WAV audio', async ({ page }) => {
  await page.addInitScript(() => {
    const play = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function () {
      HTMLMediaElement.prototype.play = play;
      return Promise.reject(new DOMException('Gesture required', 'NotAllowedError'));
    };
  });
  const requests = await setup(page, 'chat', { speech: true });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  await page.locator('.message-assistant .message-read').click();
  const status = page.locator('.read-aloud-status');
  await expect(status.getByRole('button', { name: 'Play' })).toBeVisible();
  expect(requests.filter(r => r.method === 'speech.synthesize')).toHaveLength(1);
  await status.getByRole('button', { name: 'Play' }).click();
  await expect.poll(() => requests.filter(r => r.method === 'speech.synthesize').length).toBe(2);
  await expect(status).toContainText('Stopped');
  expect(requests.filter(r => r.method === 'speech.synthesize').map(r => r.params.text)).toEqual(['First sentence.', 'Second sentence.']);
  expect(requests.filter(r => ['agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
});

test('A slow prefetch waits at the boundary; a failed prefetch does not interrupt the playing clip', async ({ page }) => {
  await page.addInitScript(() => {
    HTMLMediaElement.prototype.play = function () {
      window.clip = this;
      this.dispatchEvent(new Event('playing'));
      return Promise.resolve();
    };
  });
  let second;
  let count = 0;
  await setup(page, 'chat', { speech: true, pages: 3, interceptSpeech(respond, reject) {
    count++;
    if (count === 1) respond();
    else if (count === 2) second = respond;
    else reject();
  } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Kokoro · am_adam' });
  await page.locator('.message-assistant .message-read').click();
  const status = page.locator('.read-aloud-status');
  await expect.poll(() => count).toBe(2);
  await expect(status).toContainText('Reading');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(status.locator('span')).toHaveText('Preparing 2');
  second();
  await expect.poll(() => count).toBe(3);
  await expect(status).toContainText('Reading');
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(page.getByText('Speech service busy', { exact: true })).toBeVisible();
  await expect(status).toBeHidden();
  expect(count).toBe(3);
});

test('Local Stop during synthesis drops a late response; a failed retry never uses browser speech', async ({ page }) => {
  await page.addInitScript(() => {
    window.spoken = 0;
    Object.defineProperty(window, 'speechSynthesis', { value: {
      speak() { window.spoken++; }, cancel() {},
    } });
  });
  let first;
  const requests = await setup(page, 'chat', { speech: true, interceptSpeech(respond, reject) {
    if (!first) first = respond;
    else reject();
  } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  const button = page.locator('.message-assistant .message-read');
  const status = page.locator('.read-aloud-status');
  await button.click();
  await expect(status).toContainText('Preparing');
  await expect.poll(() => typeof first).toBe('function');
  await button.click();
  await expect(status).toContainText('Stopped');
  first();
  await button.click();
  await expect(page.getByText('Speech service busy', { exact: true })).toBeVisible();
  await expect(status).toBeHidden();
  expect(requests.filter(r => r.method === 'blobs.read')).toHaveLength(0);
  expect(await page.evaluate(() => window.spoken)).toBe(0);
});

test('A split increases the clip total without counting the rejected download', async ({ page }) => {
  const { calls } = await automaticSpeech(page, { interceptSpeech(respond, reject, text) {
    if (text === 'Second sentence.') reject(-32020);
    else respond();
  } });
  const read = page.locator('.message-assistant .message-read');
  await read.click();
  const progress = page.locator('.read-aloud-status span');
  await expect(progress).toHaveText('Reading 1 of 3 (3)');
  expect(calls()).toHaveLength(4);
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(progress).toHaveText('Reading 2 of 3 (3)');
  expect(await spokenSentence(page)).toEqual(['Second sentence.']);
  await page.evaluate(() => window.clip.dispatchEvent(new Event('ended')));
  await expect(progress).toHaveText('Reading 3 of 3 (3)');
  expect(await spokenSentence(page)).toEqual(['Second sentence.']);
  await read.click();
  await read.click();
  await expect(progress).toHaveText('Reading 1 of 3 (3)');
  expect(calls()).toHaveLength(4);
});

test('Oversized audio splits only the unplayed segment and reads every sentence once', async ({ page }) => {
  await page.addInitScript(() => {
    HTMLMediaElement.prototype.play = function () {
      this.dispatchEvent(new Event('playing'));
      setTimeout(() => this.dispatchEvent(new Event('ended')), 5);
      return Promise.resolve();
    };
  });
  const accepted = [];
  const requests = await setup(page, 'chat', { speech: true, pages: 3, interceptSpeech(respond, reject, text) {
    if ([...text].length > 8) reject(-32020);
    else { accepted.push(text); respond(); }
  } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Kokoro · af_heart' });
  await page.locator('.message-assistant .message-read').click();
  await expect.poll(() => accepted.join('').replace(/\s/g, '')).toBe('Firstsentence.Secondsentence.Thirdsentence.');
  await expect(page.locator('.read-aloud-status')).toContainText('Stopped');
  expect(requests.filter(r => ['agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
  expect(requests.filter(r => r.method === 'speech.synthesize').length).toBeLessThan(30);
});

test('Long visible selections preserve all Unicode text through bounded ordered RPC segments', async ({ page }) => {
  await page.addInitScript(() => {
    HTMLMediaElement.prototype.play = function () {
      this.dispatchEvent(new Event('playing'));
      setTimeout(() => this.dispatchEvent(new Event('ended')), 5);
      return Promise.resolve();
    };
  });
  const selectionText = Array.from({ length: 10 }, (_, i) => `Paragraph ${i} 🚀🚀🚀🚀🚀 plain words ${'x'.repeat(180)}.`).join(' ');
  const accepted = [];
  const requests = await setup(page, 'chat', { speech: true, selectionText, interceptSpeech(respond, _reject, text) {
    accepted.push(text);
    respond();
  } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  await page.locator('.message-assistant .message-read').click();
  await expect.poll(() => accepted.join('').replace(/\s/g, '')).toBe(selectionText.replace(/\s/g, ''));
  await expect(page.locator('.read-aloud-status')).toContainText('Stopped');
  expect(accepted.length).toBeGreaterThan(10);
  expect(accepted.every(text => [...text].length <= 120 && text.length > 0)).toBe(true);
  expect(requests.filter(r => ['agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
});

test('Indivisible oversized audio fails finitely without playing or persistent fallback', async ({ page }) => {
  await page.addInitScript(() => {
    window.plays = 0;
    HTMLMediaElement.prototype.play = function () { window.plays++; return Promise.resolve(); };
  });
  const requests = await setup(page, 'chat', { speech: true, interceptSpeech(_respond, reject) { reject(-32020); } });
  await page.locator('.conversation-list button').filter({ hasText: 'Raw fixture' }).click();
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  await page.locator('.message-assistant .message-read').click();
  await expect(page.getByText('Local speech audio is too large even for one character; playback stopped.', { exact: true })).toBeVisible();
  await expect(page.locator('.read-aloud-status')).toBeHidden();
  expect(requests.filter(r => r.method === 'speech.synthesize').length).toBeLessThanOrEqual(8);
  expect(requests.filter(r => ['agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
  expect(await page.evaluate(() => window.plays)).toBe(0);
});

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

test('Detached Graph text can be read locally without a session or persistence', async ({ page }) => {
  await page.addInitScript(() => {
    HTMLMediaElement.prototype.play = function () {
      this.dispatchEvent(new Event('playing'));
      return Promise.resolve();
    };
  });
  const requests = await setup(page, 'graph', { speech: true, detached: true });
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Kokoro · af_heart' });
  const search = page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' });
  await search.fill(id('f'));
  await page.locator('.graph-search-results button').first().click();
  const read = page.locator('.graph-message-sidebar .message-read');
  await expect(read).toBeEnabled();
  const lookups = requests.filter(r => ['messages.read', 'sessions.get', 'sessions.state', 'messages.ancestors'].includes(r.method)).length;
  await read.click();
  await expect(page.locator('.read-aloud-status')).toContainText('Reading');
  expect(requests.filter(r => r.method === 'speech.synthesize')[0].params.text).toContain('Heading');
  expect(requests.filter(r => ['messages.read', 'sessions.get', 'sessions.state', 'messages.ancestors'].includes(r.method))).toHaveLength(lookups);
  expect(requests.filter(r => ['agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
  await read.click();
  await expect(page.locator('.read-aloud-status')).toContainText('Stopped');
});

test('Graph message and session-head inspectors both offer Raw', async ({ page }) => {
  const requests = await setup(page, 'graph', { speech: true });
  await page.getByLabel('Assistant voice').selectOption({ label: 'Local · Piper · lessac' });
  await expect(page.locator('.graph-canvas')).toBeVisible();
  const search = page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' });
  for (const query of [id('f'), 'Raw fixture']) {
    await search.fill(query);
    await page.locator('.graph-search-results button').first().click();
    const card = page.locator('.graph-message-sidebar .message');
    await expect(card.locator('.message-read')).toHaveAttribute('title', /local voice/);
    await expect(card.locator('.message-read')).toBeEnabled();
    await expect(card.locator('.markdown-view h1')).toHaveText('Heading');
    await card.getByRole('button', { name: 'Raw', exact: true }).click();
    await expectRaw(card, source);
    await card.getByRole('button', { name: 'Raw', exact: true }).click();
    await expect(card.locator('.markdown-view h1')).toHaveText('Heading');
  }
  expect(requests.filter(r => ['speech.synthesize', 'agents.invoke', 'blobs.read', 'blobs.upload'].includes(r.method))).toHaveLength(0);
});
