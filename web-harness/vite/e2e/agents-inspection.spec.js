import { test, expect } from '@playwright/test';

// Synthetic auth/RPC only: never reads a real configured prompt or invokes a provider/tool.
const instructions = 'System prompt\n\nGuidelines:\n- Full guidance\n\n<available_skills>\n  <skill><name>guide</name><description>Use for guidance</description></skill>\n</available_skills>\n\nWhen a task matches an available skill, follow its instructions.\n<img src=x onerror=alert(1)>\n' + 'Complete guidance 📝\n'.repeat(1000);
const tools = [{ name: 'inspection', functions: [{ name: 'inspect', description: 'Complete function description', inputSchema: { properties: {}, required: [], additionalProperties: false } }] }];

async function setup(page, { failOnce = false, defer = false } = {}) {
  const requests = [], pending = [];
  let failed = false;
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    requests.push(request);
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'instructions-fixture', identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
        methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'agents.list', 'tools.list', 'agents.skills', 'agents.instructions', 'blobs.list'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
      });
      case 'sessions.list': case 'blobs.list': return reply([]);
      case 'events.subscribe': return reply({
        subscriptionId: `sub-${request.id}`, streamId: 'fixture', nonce: request.params.nonce,
        startSequence: 0, messages: [], sessions: [], pending: [], scope: request.params.scope,
      });
      case 'events.unsubscribe': return reply({});
      case 'agents.list': return reply(['assistant', 'presence-only']);
      case 'tools.list': return reply(tools);
      case 'agents.skills': return reply({ skills: [{ name: 'guide', description: 'Use for guidance', disableModelInvocation: false, documentCount: 1 }], modelDiscoveryAvailable: true });
      case 'agents.instructions':
        if (failOnce && !failed) {
          failed = true;
          return ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, error: { code: -32007, message: 'Instruction context unavailable' } }));
        }
        if (defer) return pending.push(reply);
        return reply({ instructions, tools });
      default: throw new Error(`Unexpected RPC: ${request.method}`);
    }
  }));
  await page.goto('/#/agents');
  const card = page.locator('.agent-tools-card').filter({ has: page.locator('h3', { hasText: /^assistant$/ }) });
  await expect(card).toBeVisible();
  return { card, requests, pending, inspections: () => requests.filter(r => r.method === 'agents.instructions') };
}

for (const width of [1200, 390]) {
  test(`Inspect row keeps complete instructions separate from tool schemas at width ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const fixture = await setup(page);
    const { card } = fixture;
    await expect(card.locator('.agent-inspection-actions')).toContainText('Inspect:');
    await expect(card.locator('.agent-inspection-actions button')).toHaveText(['Tools', 'Skills', 'Instructions']);
    expect(fixture.inspections()).toHaveLength(0);
    const presence = page.locator('.agent-tools-card').filter({ hasText: 'presence-only' });
    await expect(presence.getByRole('button', { name: 'Inspect instructions for presence-only', exact: true })).toBeDisabled();
    const toggle = card.getByRole('button', { name: 'Inspect instructions for assistant', exact: true });
    await toggle.focus();
    await page.keyboard.press('Enter');
    const prompt = card.getByRole('region', { name: 'Full instructions for assistant', exact: true });
    await expect(prompt).toBeVisible();
    await expect.poll(() => prompt.textContent()).toBe(instructions);
    await expect(card.locator('.agent-instructions pre')).toHaveCount(1);
    await expect(card.getByRole('heading', { name: 'Full instructions', exact: true })).toHaveCount(0);
    await expect(card.locator('.agent-instructions')).not.toContainText('Configured agent in its default workspace.');
    await expect(card.locator('.agent-instructions')).not.toContainText('Available tools / function schemas');
    await expect(prompt.locator('img, script')).toHaveCount(0);
    await expect(prompt).toHaveAttribute('tabindex', '0');
    await expect(toggle).toHaveAttribute('aria-expanded', 'true');
    await expect(toggle).toBeFocused();
    expect(fixture.inspections()).toHaveLength(1);
    expect(fixture.inspections()[0].params).toEqual({ agentId: 'assistant' });
    expect(fixture.requests.filter(r => ['tools.list', 'agents.skills'].includes(r.method))).toHaveLength(0);
    await toggle.click();
    await expect(card.locator('.agent-instructions')).toBeHidden();
    await expect(card.locator('.agent-instructions pre')).toHaveCount(0);
    expect(fixture.inspections()).toHaveLength(1);
    await toggle.click();
    await expect(prompt).toBeVisible();
    expect(fixture.inspections()).toHaveLength(2);
    await card.getByRole('button', { name: 'Inspect skills for assistant', exact: true }).click();
    await expect(card.getByRole('link', { name: 'guide', exact: true })).toHaveAttribute('href', '#/skills/guide');
    await expect(prompt).toBeVisible();
    await card.getByRole('button', { name: 'Inspect tools for assistant', exact: true }).click();
    await expect(card.locator('.agent-tools-panel')).toContainText('inspect');
    await card.locator('.agent-tools-panel summary').filter({ hasText: 'Function inspect' }).click();
    await expect(card.locator('.agent-tools-panel')).toContainText('Complete function description');
    expect(fixture.requests.filter(r => r.method === 'tools.list')).toHaveLength(1);
    await expect(prompt).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  });
}

test('instruction inspection failure is visible and retried only by explicit action', async ({ page }) => {
  const fixture = await setup(page, { failOnce: true });
  const toggle = fixture.card.getByRole('button', { name: 'Inspect instructions for assistant', exact: true });
  await toggle.click();
  await expect(fixture.card.getByRole('alert')).toContainText('Instruction context unavailable');
  await expect(toggle).toHaveText('Retry instructions');
  expect(fixture.inspections()).toHaveLength(1);
  await toggle.click();
  await expect(fixture.card.getByRole('region', { name: 'Full instructions for assistant', exact: true })).toBeVisible();
  expect(fixture.inspections()).toHaveLength(2);
});

test('leaving the page discards inspection and ignores its late response', async ({ page }) => {
  const fixture = await setup(page, { defer: true });
  const toggle = () => fixture.card.getByRole('button', { name: 'Inspect instructions for assistant', exact: true });
  await toggle().click();
  await expect(toggle()).toBeDisabled();
  await expect.poll(() => fixture.pending.length).toBe(1);
  await page.evaluate(() => { location.hash = '#/blobs'; });
  await expect(fixture.card).toHaveCount(0);
  fixture.pending[0]({ instructions: 'stale result', tools: [] });
  await page.evaluate(() => { location.hash = '#/agents'; });
  await expect(fixture.card).toBeVisible();
  await expect(fixture.card.locator('.agent-instructions')).toBeHidden();
  await toggle().click();
  await expect.poll(() => fixture.pending.length).toBe(2);
  fixture.pending[1]({ instructions: 'fresh result', tools });
  await expect(fixture.card.getByRole('region', { name: 'Full instructions for assistant', exact: true })).toHaveText('fresh result');
  expect(fixture.inspections()).toHaveLength(2);
});
