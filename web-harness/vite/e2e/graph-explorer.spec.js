import { readFile } from 'node:fs/promises';
import { expect, test } from '@playwright/test';
import { ACTION, createEngine, STRIDE } from '../graph-explorer/engine.js';
import { createLiveProjection } from '../graph-explorer/live-projection.js';

const idOf = number => `sha256:${number.toString(16).padStart(64, '0')}`;
const headerOf = (number, parent = number - 1) => ({
  id: idOf(number),
  timestamp: new Date(Date.UTC(2026, 0, 1, 0, 0, number)).toISOString().replace('.000Z', 'Z'),
  agentId: 'graph-test-agent', role: 'assistant', blobIds: [],
  ...(parent ? { parentId: idOf(parent) } : {}),
});
const cursorOf = ({ id, timestamp }) => ({ id, timestamp });
const detailOf = ({ id }, childCount, sessions = []) => ({
  id, childCount, sessions, moreSessions: false, pairedWithParent: false,
});
const liveSessionOf = (id, title, head = null) => ({
  id, info: { title }, head, agentIds: ['graph-test-agent'], messageCount: head ? 1 : 0, revision: 1,
});

const startupRequests = ['initialize', 'events.subscribe', 'messages.page', 'sessions.page'];

const firstSessionPage = (sessions = []) => params => {
  expect(params).toEqual({ limit: 32 });
  return { sessions };
};

async function mockGraphRpc(page, messagePage, sessionPage = firstSessionPage()) {
  const requests = [];
  let notify;
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(async raw => {
    const request = JSON.parse(String(raw));
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    requests.push(request.method);
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'graph-explorer-test',
        identity: { id: 'test', role: 'operator', agentIds: ['user-test', 'web-user-test'] },
        methods: ['messages.page', 'messages.read', 'events.subscribe', 'events.unsubscribe', 'sessions.activity', 'sessions.page'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: [],
      });
      case 'events.subscribe': {
        const { nonce, scope } = request.params;
        expect(nonce).toBeTruthy();
        expect(scope).toEqual({ kind: 'graph' });
        const feed = { subscriptionId: 'graph-messages', nonce, streamId: 'graph-stream' };
        let sequence = 0;
        notify = change => ws.send(JSON.stringify({
          jsonrpc: '2.0', method: 'events.update', params: { ...feed, sequence: ++sequence, change },
        }));
        return reply({ ...feed, startSequence: 0, messages: [], sessions: [], pending: [], scope });
      }
      case 'messages.page': return reply(await messagePage(request.params));
      case 'sessions.page': return reply(await sessionPage(request.params));
      default:
        ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, error: { code: -32601, message: 'Unexpected RPC in Graph Explorer' } }));
    }
  }));
  return { requests, notify: change => notify(change) };
}

test('Graph Explorer pages 512 headers by default, then loads the rest on demand', async ({ page }) => {
  const history = Array.from({ length: 513 }, (_, i) => headerOf(513 - i));
  const pageReplies = [];
  const { requests, notify } = await mockGraphRpc(page, params => {
    const previous = pageReplies.at(-1);
    expect(params).toEqual({ graph: true, limit: 32, ...(previous ? { before: cursorOf(previous.at(-1)) } : {}) });
    const offset = params.before ? history.findIndex(header => header.id === params.before.id) + 1 : 0;
    const messages = history.slice(offset, offset + params.limit);
    pageReplies.push(messages);
    return {
      messages,
      graph: messages.map(header => header.id === history[0].id
        ? detailOf(header, 0, [{ id: 'graph-history', title: 'Graph history' }])
        : detailOf(header, 1)),
      ...(offset + messages.length < history.length ? { next: cursorOf(messages.at(-1)) } : {}),
    };
  });

  await page.goto('/#/graph-explorer');
  const graph = page.locator('#graph-explorer');
  const canvas = graph.locator('canvas');
  const loadAll = graph.locator('.gx-load-all');
  const unknownParents = graph.locator('.gx-unknown-parents');
  const fit = graph.getByRole('button', { name: 'Fit view' });
  const zoom = graph.locator('.gx-zoom');
  await expect(loadAll).toBeEnabled();
  await expect(loadAll).toBeVisible();
  await expect(graph.locator('.gx-backend')).toBeVisible();
  await expect(canvas).toHaveCount(1);
  await expect(canvas).toBeVisible();
  await expect(unknownParents).toBeVisible();
  await expect(page.locator('#graph-explorer-tools, .gx-header, .gx-footer, #graph-explorer-demo')).toHaveCount(0);
  await expect(graph.getByRole('button', { name: /demo/i })).toHaveCount(0);
  expect(requests).toEqual([...startupRequests, ...Array(15).fill('messages.page')]);
  expect(pageReplies.map(messages => messages.length)).toEqual(Array(16).fill(32));
  await canvas.evaluate(node => { node.dataset.testOriginalCanvas = 'true'; });

  await loadAll.click();
  await expect(loadAll).toBeHidden();
  await expect(unknownParents).toBeHidden();
  await expect(graph.locator('.gx-notice')).toBeHidden();
  expect(pageReplies.flat()).toEqual(history);
  expect(requests).toEqual([...startupRequests, ...Array(16).fill('messages.page')]);

  await expect(zoom).toHaveText(/^\d+%$/);
  const beforeFit = await zoom.textContent();
  await fit.click();
  await expect(zoom).not.toHaveText(beforeFit);

  // A new confirmed header with an unseen parent changes the existing graph, without another page or body read.
  notify({ kind: 'confirmed', operationId: 'graph-test-confirmed', messages: [headerOf(515, 514)], sessions: [] });
  await expect(unknownParents).toBeVisible();
  await expect(canvas).toHaveCount(1);
  await expect(canvas).toHaveAttribute('data-test-original-canvas', 'true');
  await expect(graph.locator('.gx-backend')).toBeVisible();
  expect(requests).toEqual([...startupRequests, ...Array(16).fill('messages.page')]);
});

test('Graph Explorer loads older messages and branches from canvas cards without reading bodies', async ({ page }) => {
  const older = headerOf(1);
  const head = headerOf(2);
  const branch = headerOf(3, 2);
  const pointer = { id: 'review', title: 'Review session' };
  const headDetail = detailOf(head, 1, [pointer]);
  const olderDetail = detailOf(older, 1);
  const paramsSeen = [];
  const { requests } = await mockGraphRpc(page, params => {
    paramsSeen.push(params);
    if (params.head === older.id) return { messages: [older], graph: [olderDetail] };
    if (params.parent === head.id) return { messages: [branch], graph: [detailOf(branch, 0)] };
    return { messages: [head], graph: [headDetail] };
  });

  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.goto('/#/graph-explorer');
  const graph = page.locator('#graph-explorer');
  const canvas = graph.locator('.gx-canvas');
  const unknownParents = graph.locator('.gx-unknown-parents');
  await expect(unknownParents).toBeVisible();
  const box = await canvas.boundingBox();
  const bytes = await readFile(new URL('../graph-explorer/engine.wasm', import.meta.url));
  const engine = await createEngine(bytes, box.width, box.height, true);
  const live = createLiveProjection();
  function append(header, detail) {
    live.append([{ ...header, parentId: header.parentId ?? null, ...detail }]);
    engine.project(live.snapshot());
  }
  async function clickCard(title) {
    let frame = engine.frame(16);
    while (frame.more) frame = engine.frame(16);
    // Atlas title labels use the first slot of each six-label handle.
    const handle = live.labels.findIndex(label => label?.title === title);
    const offset = frame.labels.findIndex((value, index) => index % STRIDE === STRIDE - 1 && value === handle * 6);
    expect(offset, `canvas label: ${title}`).toBeGreaterThanOrEqual(STRIDE - 1);
    const [x, y, width, height] = frame.labels.subarray(offset - STRIDE + 1, offset - STRIDE + 5);
    const position = { x: x + width / 2, y: y + height / 2 };
    engine.input(ACTION.activate, position.x, position.y);
    await canvas.click({ position });
  }

  append(head, headDetail);
  await clickCard(pointer.title);
  await clickCard('Load older messages');
  await expect(unknownParents).toBeHidden();
  append(older, olderDetail);
  await clickCard('Load branches');
  await expect.poll(() => paramsSeen).toEqual([
    { graph: true, limit: 32 },
    { graph: true, limit: 32, head: older.id },
    { graph: true, limit: 32, parent: head.id },
  ]);
  await expect(graph.locator('.gx-inspector')).toBeHidden();
  expect(requests).toEqual([...startupRequests, 'messages.page', 'messages.page']);
});

test('Graph Explorer navigates sessions and message branches without leaving the canvas', async ({ page }) => {
  const root = headerOf(1);
  const outerBranch = headerOf(2, 1);
  const fork = headerOf(3, 1);
  const parent = headerOf(4, 3);
  const branch = headerOf(5, 3);
  const head = headerOf(6, 4);
  const unloaded = headerOf(20, 6);
  const delayed = headerOf(21, 6);
  const sessions = [
    { id: 'delayed', head: delayed.id, title: 'Delayed session', archived: false },
    { id: 'empty', head: null, title: 'Empty session', archived: false },
    { id: 'remote', head: unloaded.id, title: 'Unloaded session', archived: true },
    { id: 'resident', head: head.id, title: 'Resident session', archived: false },
  ];
  const paramsSeen = [];
  let releaseDelayedReply;
  const delayedReply = new Promise(resolve => { releaseDelayedReply = resolve; });
  const headPage = header => ({ messages: [header], graph: [detailOf(header, 0)] });
  const { requests, notify } = await mockGraphRpc(page, params => {
    paramsSeen.push(params);
    if (params.head === delayed.id) return delayedReply;
    if (params.head === unloaded.id) return headPage(unloaded);
    return {
      messages: [head, branch, parent, fork, outerBranch, root],
      graph: [detailOf(head, 2), detailOf(branch, 0), detailOf(parent, 1),
        detailOf(fork, 2), detailOf(outerBranch, 0), detailOf(root, 2)],
    };
  }, firstSessionPage(sessions));

  await page.setViewportSize({ width: 1550, height: 960 });
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.goto('/#/graph-explorer');
  const graph = page.locator('#graph-explorer');
  const canvas = graph.locator('.gx-canvas');
  const nav = graph.locator('nav.gx-navigation');
  const unknownParents = graph.locator('.gx-unknown-parents');
  const sidebar = page.locator('#sidebar-content');
  const sessionList = sidebar.getByRole('list', { name: 'Sessions' });
  const resident = sessionList.getByRole('button', { name: 'Resident session' });
  const remote = sessionList.getByRole('button', { name: 'Unloaded session Archived' });
  await expect(sidebar.getByRole('heading', { name: 'Sessions' })).toBeVisible();
  await expect(sessionList.locator('.session-name')).toHaveText([
    'Delayed session', 'Empty session', 'Unloaded session', 'Resident session',
  ]);
  await expect(sessionList.getByRole('button', { name: 'Empty session Empty' })).toBeDisabled();
  await expect(canvas).toBeVisible();
  await canvas.evaluate(node => { node.dataset.testOriginalCanvas = 'true'; });

  await resident.click();
  await expect(nav).toHaveAttribute('data-selected-id', head.id);
  await expect(resident).toHaveAttribute('aria-current', 'true');
  await nav.getByRole('button', { name: 'Parent', exact: true }).click();
  await expect(nav).toHaveAttribute('data-selected-id', parent.id);
  await nav.getByRole('button', { name: 'Previous fork' }).click();
  await expect(nav).toHaveAttribute('data-selected-id', fork.id);
  await nav.getByRole('button', { name: 'Branches (2)', exact: true }).click();
  const choices = nav.locator('.gx-branches button[data-child-id]');
  await expect(choices).toHaveCount(2);
  await nav.locator(`.gx-branches button[data-child-id="${branch.id}"]`).click();
  await expect(nav).toHaveAttribute('data-selected-id', branch.id);
  expect(requests).toEqual(startupRequests);

  await remote.click();
  await expect(nav).toHaveAttribute('data-selected-id', unloaded.id);
  await expect(remote).toHaveAttribute('aria-current', 'true');
  await sessionList.getByRole('button', { name: 'Delayed session' }).click();
  await expect.poll(() => paramsSeen).toEqual([
    { graph: true, limit: 32 },
    { graph: true, head: unloaded.id, limit: 32 },
    { graph: true, head: delayed.id, limit: 32 },
  ]);
  await resident.click();
  await expect(nav).toHaveAttribute('data-selected-id', head.id);
  await expect(unknownParents).toBeHidden();
  releaseDelayedReply(headPage(delayed));
  await delayedReply;
  // Wait for a later graph update to reach the worker before checking the stale jump.
  notify({ kind: 'confirmed', operationId: 'after-delayed-head', messages: [headerOf(23, 22)], sessions: [] });
  await expect(unknownParents).toBeVisible();
  await expect(nav).toHaveAttribute('data-selected-id', head.id);
  await expect(resident).toHaveAttribute('aria-current', 'true');
  await expect(canvas).toHaveCount(1);
  await expect(canvas).toHaveAttribute('data-test-original-canvas', 'true');
  await expect(graph.locator('.gx-inspector')).toBeHidden();
  await expect(page).toHaveURL(/\/#\/graph-explorer$/);
  expect(requests).toEqual([...startupRequests, 'messages.page', 'messages.page']);
});

test('Graph Explorer lists a live session after an empty page and jumps only when clicked', async ({ page }) => {
  const first = headerOf(1);
  const moved = headerOf(2);
  const { requests, notify } = await mockGraphRpc(page, params => {
    if (!params.head) return { messages: [], graph: [] };
    expect(params).toEqual({ graph: true, limit: 32, head: moved.id });
    return { messages: [moved], graph: [detailOf(moved, 0)] };
  });

  await page.goto('/#/graph-explorer');
  const sidebar = page.locator('#sidebar-content');
  const sessionList = sidebar.getByRole('list', { name: 'Sessions' });
  const nav = page.locator('#graph-explorer nav.gx-navigation');
  await expect(sidebar.getByRole('status')).toHaveText('No sessions.');

  notify({ kind: 'confirmed', operationId: 'new-session', messages: [first],
    sessions: [liveSessionOf('live', 'Live session', first.id)] });
  const session = sessionList.getByRole('button', { name: 'Live session', exact: true });
  await expect(session).toBeVisible();
  await expect(nav).toBeHidden();
  await session.click();
  await expect(nav).toHaveAttribute('data-selected-id', first.id);
  expect(requests).toEqual(startupRequests);

  notify({ kind: 'confirmed', operationId: 'move-session', messages: [],
    sessions: [{ ...liveSessionOf('live', 'Moved session', moved.id), revision: 2 }] });
  await expect(sessionList.locator('.session-name')).toHaveText(['Moved session']);
  await expect(nav).toHaveAttribute('data-selected-id', first.id);
  expect(requests).toEqual(startupRequests);

  await sessionList.getByRole('button', { name: 'Moved session', exact: true }).click();
  await expect(nav).toHaveAttribute('data-selected-id', moved.id);
  expect(requests).toEqual([...startupRequests, 'messages.page']);
});

test('Graph Explorer merges live sessions within the covered page in ID order', async ({ page }) => {
  const pointer = (id, title) => ({ id, title, head: null, archived: false });
  let releasePage;
  const pendingPage = new Promise(resolve => { releasePage = resolve; });
  const { requests, notify } = await mockGraphRpc(page, () => ({ messages: [], graph: [] }), params => {
    if (!params.after) {
      expect(params).toEqual({ limit: 32 });
      return { sessions: [pointer('m', 'Middle')], next: 'm' };
    }
    expect(params).toEqual({ after: 'm', limit: 32 });
    return pendingPage;
  });

  await page.goto('/#/graph-explorer');
  const sidebar = page.locator('#sidebar-content');
  const names = sidebar.getByRole('list', { name: 'Sessions' }).locator('.session-name');
  const more = sidebar.getByRole('button', { name: 'More sessions' });
  await expect(names).toHaveText(['Middle']);
  await expect(more).toBeEnabled();

  notify({ kind: 'confirmed', operationId: 'before-page', messages: [], sessions: [
    liveSessionOf('z', 'Beyond cursor'), liveSessionOf('a', 'Before cursor'),
  ] });
  await expect(names).toHaveText(['Before cursor', 'Middle']);
  expect(requests).toEqual(startupRequests);

  await more.click();
  await expect.poll(() => requests).toEqual([...startupRequests, 'sessions.page']);
  notify({ kind: 'confirmed', operationId: 'during-page', messages: [], sessions: [
    liveSessionOf('r', 'Latest title'), liveSessionOf('p', 'Missing from page'),
    { ...liveSessionOf('a', 'Updated before cursor'), revision: 2 },
    { ...liveSessionOf('z', 'Still beyond cursor'), revision: 2 },
  ] });
  await expect(names).toHaveText(['Updated before cursor', 'Middle']);
  releasePage({ sessions: [pointer('r', 'Stale title'), pointer('t', 'New cursor')], next: 't' });
  await expect(names).toHaveText(['Updated before cursor', 'Middle', 'Missing from page', 'Latest title', 'New cursor']);
  await expect(more).toBeEnabled();
  expect(requests).toEqual([...startupRequests, 'sessions.page']);
});
