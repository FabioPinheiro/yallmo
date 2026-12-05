import { test, expect } from '@playwright/test';

// Standalone renderer fixture: no application RPC, auth, stored conversations or providers.
const message = (id, parentId = null, seconds = 0) => ({ id, parentId, role: 'user', author: 'human',
  timestamp: new Date(Date.UTC(2026, 0, 1) + seconds * 1000).toISOString() });

async function setup(page, messages = [], sessions = []) {
  await page.route('**/graph-layout-fixture', route => route.fulfill({ contentType: 'text/html', body: `<!doctype html>
    <html><head><link rel="stylesheet" href="/style.css"></head>
    <body><div id="fixture" style="display:flex;width:1100px;height:720px"></div></body></html>` }));
  await page.goto('/graph-layout-fixture');
  await page.evaluate(async ({ messages, sessions }) => {
    const { createConversationGraph } = await import('/conversation-graph.js');
    const host = document.getElementById('fixture');
    window.fixtureGraph = createConversationGraph(host, (id, body) => {
      body.textContent = `Inspecting ${id}`;
      return () => {};
    });
    window.fixtureGraph.update(messages, sessions);
    window.fixtureCy = host.querySelector('.graph-canvas')._cyreg.cy;
  }, { messages, sessions });
  await expect(page.locator('.graph-canvas')).toBeVisible();
}

const geometry = page => page.evaluate(() => {
  const cy = window.fixtureCy;
  return { positions: cy.nodes().map(node => [node.id(), { ...node.position() }]),
    pan: { ...cy.pan() }, zoom: cy.zoom(), selected: cy.$(':selected').map(node => node.id()) };
});

test('parent-child edges stay visible and point down when a newer fork appends to the right', async ({ page }) => {
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await setup(page, [message('root'), message('old-conversation', null, 20), message('existing-child', 'root', 21)]);
  await page.evaluate(child => window.fixtureGraph.appendMessages([child]), message('new-child', 'root', 23));
  const edge = await page.evaluate(() => {
    const cy = window.fixtureCy, edge = cy.getElementById('parent:new-child');
    return { source: cy.getElementById('message:root').position(), target: cy.getElementById('message:new-child').position(),
      start: edge.sourceEndpoint(), end: edge.targetEndpoint(), bends: edge.segmentPoints(), warning: edge.data('layoutWarning') };
  });
  expect(edge.target.x).toBeGreaterThan(edge.source.x);
  expect(edge.target.y).toBeGreaterThan(edge.source.y);
  expect(edge.warning).toBe(false);
  for (const point of [edge.start, edge.end, ...edge.bends]) {
    expect(Number.isFinite(point.x)).toBe(true);
    expect(Number.isFinite(point.y)).toBe(true);
  }
  expect(Math.hypot(edge.end.x - edge.start.x, edge.end.y - edge.start.y)).toBeGreaterThan(50);
  expect(errors).toEqual([]);
});

test('Reorganize uses top-down rows while retaining selection, details, filter and stable live geometry', async ({ page }) => {
  const messages = [message('a'), message('b', null, 20), message('a-child', 'a', 23),
    message('b-child', 'b', 24), message('a-tip', 'a-child', 25), message('b-tip', 'b-child', 26)];
  const sessions = [{ id: 'a-session', head: 'a-tip' }, { id: 'b-session', head: 'b-tip' }];
  await setup(page, messages, sessions);
  await page.evaluate(() => window.fixtureGraph.navigateMessage('a-child'));
  const sidebar = page.locator('.graph-message-sidebar');
  await expect(sidebar).toContainText('Inspecting a-child');
  await expect(page.locator('.graph-filter select')).toHaveValue('siblings');
  await page.getByRole('button', { name: 'Reorganize', exact: true }).click();
  const packed = await geometry(page);
  const positions = new Map(packed.positions);
  for (const prefix of ['a', 'b']) {
    expect(positions.get(`message:${prefix}`).y).toBe(0);
    expect(positions.get(`message:${prefix}`).x).toBe(positions.get(`message:${prefix}-child`).x);
    expect(positions.get(`message:${prefix}`).x).toBe(positions.get(`message:${prefix}-tip`).x);
  }
  expect(packed.selected).toEqual(['message:a-child']);
  await expect(sidebar).toContainText('Inspecting a-child');
  await expect(page.locator('.graph-filter select')).toHaveValue('siblings');
  await page.evaluate(({ messages, sessions }) => window.fixtureGraph.update(messages, sessions), { messages, sessions });
  expect(await geometry(page)).toEqual(packed);
  await page.getByRole('button', { name: 'Reorganize', exact: true }).click();
  expect(await geometry(page)).toEqual(packed);
  await page.locator('.graph-filter select').selectOption('all');
  expect(await page.evaluate(() => window.fixtureCy.$('.filtered').length)).toBe(0);
});

test('Reorganize is unavailable for an empty inventory and supports keyboard activation', async ({ page }) => {
  await setup(page);
  const button = page.getByRole('button', { name: 'Reorganize', exact: true });
  await expect(button).toBeDisabled();
  await page.evaluate(messages => window.fixtureGraph.update(messages, []), [message('root'), message('child', 'root')]);
  await expect(button).toBeEnabled();
  await button.focus();
  await page.keyboard.press('Enter');
  await expect(button).toBeFocused();
  const packed = await geometry(page);
  expect(packed.positions).toHaveLength(2);
});


test('all real ancestry arrows point down and session associations have no upward arrowhead', async ({ page }) => {
  const messages = [message('root', null, 1e8), message('left', 'root', 0), message('right', 'root', -100),
    message('tip', 'left', 1e9), message('unrelated', null, 100)];
  await setup(page, messages, [{ id: 'work', head: 'tip' }]);
  const check = () => page.evaluate(() => {
    const cy = window.fixtureCy;
    return { arrows: cy.edges('[kind = "ancestry"]').map(edge => ({
      parent: edge.source().position('y'), child: edge.target().position('y'),
      start: edge.sourceEndpoint(), end: edge.targetEndpoint()
    })), headArrow: cy.getElementById('head:work').style('target-arrow-shape') };
  });
  for (let pass = 0; pass < 2; pass++) {
    const scene = await check();
    for (const arrow of scene.arrows) {
      expect(arrow.child).toBeGreaterThan(arrow.parent);
      expect(arrow.end.y).toBeGreaterThan(arrow.start.y);
    }
    expect(scene.headArrow).toBe('none');
    await page.getByRole('button', { name: 'Reorganize', exact: true }).click();
  }
  const fixed = await geometry(page);
  await page.evaluate(({ messages, sessions }) => window.fixtureGraph.update(messages.toReversed(), sessions),
    { messages, sessions: [{ id: 'work', head: 'tip', title: 'Renamed' }] });
  expect(await geometry(page)).toEqual(fixed);
});


test('paginated graph bootstrap paints once, only after all ancestors are available', async ({ page }) => {
  const root = { id: `sha256:${'a'.repeat(64)}`, agentId: 'human', timestamp: '2026-01-01T00:00:00Z', role: 'user', blobIds: [] };
  const child = { ...root, id: `sha256:${'b'.repeat(64)}`, parentId: root.id, timestamp: '2025-01-01T00:00:00Z' };
  let release, notify, baseline;
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    if (request.method === 'initialize') return reply({
      serverInstanceId: 'layout-bootstrap-test', identity: { id: 'test', role: 'operator', agentIds: ['user-test', 'web-user-test'] },
      methods: ['events.subscribe', 'events.read', 'events.unsubscribe'], notifications: ['events.update'],
      maxBlobChunkBytes: 16384, configuredAgentIds: []
    });
    if (request.method === 'events.subscribe') {
      baseline = { subscriptionId: 'layout-sub', streamId: 'layout-stream', nonce: request.params.nonce,
        startSequence: 0, messages: [child], sessions: [], pending: [], scope: request.params.scope };
      notify = () => ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
        subscriptionId: baseline.subscriptionId, streamId: baseline.streamId, nonce: baseline.nonce, sequence: 1,
        change: { kind: 'confirmed', operationId: 'same-inventory', messages: [root, child], sessions: [] }
      } }));
      return reply({ ...baseline, next: 'ancestors' });
    }
    if (request.method === 'events.read') {
      release = () => {
        const text = JSON.stringify({ ...baseline, messages: [root] });
        reply({ offset: 0, text, total: text.length, eof: true });
      };
      return;
    }
    if (request.method === 'events.unsubscribe') return reply({});
    throw new Error(`Unexpected RPC: ${request.method}`);
  }));
  await page.goto('/#/graph');
  await expect(page.locator('.graph-canvas')).toBeVisible();
  await expect.poll(() => typeof release).toBe('function');
  const scene = () => page.locator('.graph-canvas').evaluate(canvas => {
    const cy = canvas._cyreg.cy;
    return { positions: cy.nodes().map(node => [node.id(), { ...node.position() }]), pan: { ...cy.pan() }, zoom: cy.zoom() };
  });
  expect((await scene()).positions).toEqual([]);
  await expect(page.getByRole('button', { name: 'Reorganize', exact: true })).toBeDisabled();
  release();
  await expect.poll(async () => (await scene()).positions.length).toBe(2);
  const complete = await scene(), points = new Map(complete.positions);
  expect(points.get(`message:${child.id}`).y).toBeGreaterThan(points.get(`message:${root.id}`).y);
  notify();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  expect(await scene()).toEqual(complete);
});


test('visual horizontal order is chronological, while live appends stay fixed until Reorganize', async ({ page }) => {
  const nano = (id, parent, fraction) => ({ ...message(id, parent), timestamp: `2026-01-01T00:00:00.${fraction}Z` });
  const messages = [message('a-new-root', null, 20), message('z-old-root'),
    nano('z-first', 'z-old-root', '000000003'), nano('m-second', 'z-old-root', '000000004'),
    nano('a-third', 'z-old-root', '000000005'), message('first-tip', 'z-first', 10)];
  await setup(page, messages.toReversed());
  const initial = new Map((await geometry(page)).positions);
  expect(initial.get('message:z-old-root').x).toBeLessThan(initial.get('message:a-new-root').x);
  expect(initial.get('message:z-first').x).toBeLessThan(initial.get('message:m-second').x);
  expect(initial.get('message:m-second').x).toBeLessThan(initial.get('message:a-third').x);
  await page.evaluate(() => window.fixtureGraph.navigateMessage('z-old-root'));
  const selected = await geometry(page);
  const late = [nano('late-child', 'z-old-root', '000000001'), message('late-root', null, -10)];
  await page.evaluate(messages => window.fixtureGraph.appendMessages(messages), late);
  const appended = await geometry(page), points = new Map(appended.positions);
  for (const [id, position] of selected.positions) expect(points.get(id)).toEqual(position);
  expect(appended.pan).toEqual(selected.pan);
  expect(appended.zoom).toBe(selected.zoom);
  expect(points.get('message:late-child').x).toBeGreaterThan(points.get('message:a-third').x);
  expect(points.get('message:late-root').x).toBeGreaterThan(points.get('message:a-new-root').x);
  await page.getByRole('button', { name: 'Reorganize', exact: true }).click();
  const sorted = await geometry(page), ordered = new Map(sorted.positions);
  expect(ordered.get('message:late-root').x).toBeLessThan(ordered.get('message:z-old-root').x);
  expect(ordered.get('message:z-old-root').x).toBeLessThan(ordered.get('message:a-new-root').x);
  expect(ordered.get('message:late-child').x).toBeLessThan(ordered.get('message:z-first').x);
  expect(ordered.get('message:z-first').x).toBeLessThan(ordered.get('message:m-second').x);
  expect(ordered.get('message:m-second').x).toBeLessThan(ordered.get('message:a-third').x);
  expect(sorted.selected).toEqual(['message:z-old-root']);
  await expect(page.locator('.graph-message-sidebar')).toContainText('Inspecting z-old-root');
  await page.evaluate(messages => window.fixtureGraph.update(messages, []), [...messages, ...late]);
  expect(await geometry(page)).toEqual(sorted);
});
