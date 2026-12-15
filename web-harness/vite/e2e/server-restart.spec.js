import { test, expect } from '@playwright/test';
import { openSettings } from './settings-helpers.js';

// Synthetic RPC and auth only. These tests never invoke systemctl or restart a real process.
async function setup(page, { enabled = true, admin = true, role = 'operator', mode = 'accepted', width = 1200 } = {}) {
  const requests = [];
  let phase = 'old', sockets = 0, checks = 0;
  await page.setViewportSize({ width, height: 900 });
  await page.route('**/auth/session', route => {
    checks++;
    if (phase === 'offline') return route.abort('failed');
    if (phase === 'ready') return route.fulfill({ status: 401, body: '' });
    return route.fulfill({ json: { username: 'test' } });
  });
  await page.routeWebSocket('**/rpc', ws => {
    sockets++;
    ws.onMessage(raw => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
      switch (request.method) {
        case 'initialize': return reply({
          serverInstanceId: 'old-fixture', identity: { id: 'test', role, admin, agentIds: ['user-test', 'web-user-test'] },
          methods: ['turn.submit', 'events.subscribe', 'events.unsubscribe', 'sessions.list',
            ...(enabled ? ['server.restart'] : [])],
          notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
        });
        case 'sessions.list': return reply([]);
        case 'events.subscribe': return reply({
          subscriptionId: `sub-${request.id}`, streamId: 'fixture', nonce: request.params.nonce,
          startSequence: 0, messages: [], sessions: [], pending: [], scope: request.params.scope,
        });
        case 'events.unsubscribe': return reply({});
        case 'server.restart':
          if (mode === 'rejected') return ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id,
            error: { code: -32003, message: 'Forbidden' } }));
          if (mode === 'internal') return ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id,
            error: { code: -32603, message: 'Submission outcome unknown' } }));
          if (mode === 'lost') {
            phase = 'offline';
            return ws.close({ code: 1001, reason: 'Synthetic restart' });
          }
          reply({ accepted: true });
          return;
        default: throw new Error(`Unexpected RPC: ${request.method}`);
      }
    });
  });
  await page.goto('/#/chat');
  await expect(page.locator('#configured-agent option')).toHaveCount(2);
  await openSettings(page);
  return {
    requests,
    setPhase: value => { phase = value; },
    sockets: () => sockets,
    checks: () => checks,
    restarts: () => requests.filter(request => request.method === 'server.restart'),
  };
}

for (const options of [{ enabled: false }, { admin: false }, { role: 'viewer' }]) {
  test(`restart is hidden when ${options.enabled === false ? 'not advertised' : options.admin === false ? 'not an administrator' : 'not an operator'}`, async ({ page }) => {
    const fixture = await setup(page, options);
    await expect(page.locator('#server-restart')).toBeHidden();
    expect(fixture.restarts()).toHaveLength(0);
  });
}

for (const width of [1200, 390]) {
  test(`confirmation can be cancelled by button or Escape without RPC at width ${width}`, async ({ page }) => {
    const fixture = await setup(page, { width });
    const opener = page.locator('#server-restart');
    await opener.click();
    const dialog = page.getByRole('dialog', { name: 'Rebuild and restart Yallmo?' });
    await expect(dialog).toBeVisible();
    expect(await dialog.evaluate(element => element.matches(':modal'))).toBe(true);
    await expect(dialog.getByRole('button', { name: 'Cancel', exact: true })).toBeFocused();
    await expect(dialog).toContainText('interrupts active work');
    await dialog.getByRole('button', { name: 'Cancel', exact: true }).click();
    await expect(dialog).toBeHidden();
    if (width > 700) await expect(opener).toBeFocused();
    await openSettings(page);
    await opener.click();
    await page.keyboard.press('Escape');
    await expect(dialog).toBeHidden();
    expect(fixture.restarts()).toHaveLength(0);
  });
}

for (const width of [1200, 390]) {
test(`accepted restart sends empty params once, ignores the old live session and reloads for sign-in at width ${width}`, async ({ page }) => {
  const fixture = await setup(page, { width });
  await page.locator('#server-restart').click();
  await page.getByRole('dialog', { name: 'Rebuild and restart Yallmo?' })
    .getByRole('button', { name: 'Rebuild & restart', exact: true }).click();
  await expect(page.locator('.server-restart [role=status]')).toContainText('Rebuilding and restarting');
  await expect(page.locator('.server-restart [role=status]')).toBeVisible();
  await expect(page.locator('#server-restart')).toBeDisabled();
  await expect(page.locator('#reconnect')).toBeDisabled();
  await expect.poll(fixture.checks).toBeGreaterThanOrEqual(2);
  await expect(page.getByRole('heading', { name: 'Sign in to YALLMO' })).toHaveCount(0);
  expect(fixture.restarts()).toHaveLength(1);
  expect(fixture.restarts()[0].params).toEqual({});
  fixture.setPhase('ready');
  await expect(page.getByRole('heading', { name: 'Sign in to YALLMO' })).toBeVisible({ timeout: 10000 });
  expect(fixture.restarts()).toHaveLength(1);
  expect(fixture.sockets()).toBe(1);
});
}

for (const mode of ['lost', 'internal']) {
  test(`${mode} acknowledgment never replays restart or opens another RPC connection`, async ({ page }) => {
    const fixture = await setup(page, { mode });
    await page.locator('#server-restart').click();
    await page.getByRole('dialog', { name: 'Rebuild and restart Yallmo?' })
      .getByRole('button', { name: 'Rebuild & restart', exact: true }).click();
    await expect(page.locator('.server-restart [role=status]')).toContainText('could not be confirmed');
    await expect.poll(fixture.checks).toBeGreaterThanOrEqual(2);
    await expect(page.locator('#reconnect')).toBeDisabled();
    expect(fixture.restarts()).toHaveLength(1);
    expect(fixture.sockets()).toBe(1);
    fixture.setPhase('ready');
    await expect(page.getByRole('heading', { name: 'Sign in to YALLMO' })).toBeVisible({ timeout: 10000 });
    expect(fixture.restarts()).toHaveLength(1);
  });
}

test('explicit rejection restores ordinary controls without resending restart', async ({ page }) => {
  const fixture = await setup(page, { mode: 'rejected' });
  await page.locator('#server-restart').click();
  await page.getByRole('dialog', { name: 'Rebuild and restart Yallmo?' })
    .getByRole('button', { name: 'Rebuild & restart', exact: true }).click();
  await expect(page.locator('.server-restart [role=status]')).toContainText('not permitted');
  await expect(page.locator('#reconnect')).toBeEnabled();
  await expect(page.locator('#server-restart')).toBeDisabled();
  expect(fixture.restarts()).toHaveLength(1);
  expect(fixture.checks()).toBe(1);
});
