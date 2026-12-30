import { test, expect } from '@playwright/test';
import { mockVisualViewport } from './mobile-viewport.js';

test.use({ hasTouch: true });

// Synthetic inventory only; never reads real sessions or connects to a configured provider.
async function setup(page, viewport = { width: 390, height: 640 }) {
  await page.setViewportSize(viewport);
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  const sessions = Array.from({ length: 24 }, (_, i) => ({
    id: `session-${i}`, agentIds: ['web-user-test'], messageCount: 0,
    info: { title: `Phone conversation ${i}` }, revision: 0,
  }));
  await page.routeWebSocket('**/rpc', ws => ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'mobile-navigation-test',
        identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
        methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: [],
      });
      case 'events.subscribe': return reply({
        subscriptionId: `sub-${request.id}`, streamId: 'test', nonce: request.params.nonce,
        startSequence: 0, messages: [], sessions, pending: [], scope: request.params.scope,
      });
      case 'sessions.list': return reply(sessions);
      case 'events.unsubscribe': return reply({});
      case 'blobs.list': return reply([]);
      default: throw new Error(`Unexpected RPC: ${request.method}`);
    }
  }));
  await page.goto('/#/chat');
  await expect(page.locator('.app')).toBeVisible();
  await expect(page.locator('.conversation-list .session')).toHaveCount(sessions.length);
}

const panel = page => page.locator('#sidebar-content');
const bar = page => page.locator('.sidebar-bar');
const floating = page => page.locator('.sidebar-floating-toggle');
const isOpen = page => panel(page).evaluate(element => element.matches(':popover-open'));

for (const width of [320, 1280]) {
  test(`filter and open a conversation by title or ID at ${width}px`, async ({ page }) => {
    const mobile = width === 320;
    await setup(page, { width, height: 640 });
    if (mobile) await bar(page).tap();
    const filter = panel(page).getByRole('searchbox', { name: 'Filter conversations by title or ID' });
    const rows = panel(page).locator('.conversation-list .session');
    const clear = panel(page).getByRole('button', { name: 'Clear conversation filter', exact: true });
    const empty = panel(page).getByRole('status').filter({ hasText: 'No matching conversations.' });
    await expect(filter).toBeVisible();
    await expect(clear).toBeHidden();
    await filter.fill('  CONVERSATION 19  ');
    await expect(rows).toHaveCount(1);
    await expect(rows.first()).toHaveAttribute('title', 'session-19');
    await filter.fill('not a conversation');
    await expect(rows).toHaveCount(0);
    await expect(empty).toBeVisible();
    if (mobile) await clear.tap();
    else await clear.press('Enter');
    await expect(filter).toHaveValue('');
    await expect(filter).toBeFocused();
    await expect(rows).toHaveCount(24);
    await expect(empty).toBeHidden();
    await expect(clear).toBeHidden();
    await filter.fill('SESSION-7');
    await expect(rows).toHaveCount(1);
    if (mobile) {
      await rows.first().tap();
      await expect(panel(page)).toBeHidden();
      await bar(page).tap();
      await expect(filter).toHaveValue('SESSION-7');
    } else await rows.first().press('Enter');
    await expect(rows.first()).toHaveAttribute('aria-current', 'true');
    await expect(page.locator('.toolbar-context')).toHaveText('Phone conversation 7');
  });
}

for (const viewport of [{ width: 390, height: 640 }, { width: 320, height: 480 }, { width: 640, height: 320 }]) {
  test(`whole bar opens a scrollable drawer and outside tap closes it at ${viewport.width}x${viewport.height}`, async ({ page }) => {
    await setup(page, viewport);
    await expect(page.locator('.sidebar-toggle')).toHaveCount(0);
    await expect(floating(page)).toBeHidden();
    await expect(panel(page)).toBeHidden();
    const box = await bar(page).boundingBox();
    expect(box.x).toBe(0);
    const toolbar = await page.locator('.toolbar-context').boundingBox();
    expect(box.x + box.width).toBeCloseTo(toolbar.x, 1);
    expect(Math.abs(box.y + box.height - toolbar.y - toolbar.height)).toBeLessThanOrEqual(1.1);
    // The right-hand empty part of the brand bar is also the trigger, not a separate Menu button.
    await bar(page).click({ position: { x: box.width - 8, y: box.height / 2 } });
    await expect.poll(() => isOpen(page)).toBe(true);
    await expect(bar(page)).toHaveAttribute('aria-expanded', 'true');
    await expect(panel(page)).toHaveAttribute('aria-modal', 'true');
    await expect(page.getByRole('button', { name: 'YALLMO — Close navigation and conversations', exact: true })).toBeFocused();
    await expect(page.locator('.main-column')).toHaveAttribute('inert', '');
    const layout = await panel(page).evaluate(element => {
      const list = element.querySelector('.conversation-list');
      return {
        scrollable: element.scrollHeight > element.clientHeight,
        listOverflow: getComputedStyle(list).overflowY,
        height: element.getBoundingClientRect().height,
      };
    });
    expect(layout.scrollable).toBe(true);
    expect(layout.listOverflow).toBe('visible');
    expect(layout.height).toBe(viewport.height);
    await panel(page).evaluate(element => { element.scrollTop = element.scrollHeight; });
    await expect(page.locator('.conversation-list .session').last()).toBeInViewport();
    // Tapping inside must not dismiss the drawer, including its non-interactive padding.
    await panel(page).click({ position: { x: 2, y: 20 } });
    await expect.poll(() => isOpen(page)).toBe(true);
    await page.touchscreen.tap(viewport.width - 8, viewport.height / 2);
    await expect(panel(page)).toBeHidden();
    await expect(bar(page)).toHaveAttribute('aria-expanded', 'false');
    await expect(page.locator('.main-column')).not.toHaveAttribute('inert', '');
    await expect(bar(page)).toBeFocused();
  });
}

for (const activation of ['tap', 'Enter', 'Space']) {
  test(`YALLMO drawer bar matches the opener and closes navigation using ${activation}`, async ({ page }) => {
    await setup(page);
    await bar(page).click();
    const close = page.getByRole('button', { name: 'YALLMO — Close navigation and conversations', exact: true });
    await expect(close).toHaveText('YALLMO');
    await expect(close).toHaveAttribute('aria-controls', 'sidebar-content');
    await expect(close).toHaveAttribute('aria-expanded', 'true');
    await expect(close).toBeFocused();
    const appearance = selector => page.locator(selector).evaluate(element => {
      const css = getComputedStyle(element);
      return [css.fontSize, css.fontWeight, css.letterSpacing, css.textAlign, css.borderWidth, css.borderRadius, css.minHeight];
    });
    expect(await appearance('.sidebar-close')).toEqual(await appearance('.sidebar-bar'));
    const box = await close.boundingBox();
    expect(box.height).toBeGreaterThanOrEqual(44);
    const panelWidth = await panel(page).evaluate(element => element.clientWidth -
      parseFloat(getComputedStyle(element).paddingLeft) - parseFloat(getComputedStyle(element).paddingRight));
    expect(box.width).toBeCloseTo(panelWidth, 1);
    if (activation === 'tap') await page.touchscreen.tap(box.x + box.width - 4, box.y + box.height / 2);
    else await page.keyboard.press(activation);
    await expect(panel(page)).toBeHidden();
    await expect(bar(page)).toHaveAttribute('aria-expanded', 'false');
    await expect(page.locator('.sidebar-close')).toHaveAttribute('aria-expanded', 'false');
    await expect(bar(page)).toBeFocused();
  });
}

test('keyboard activation, focus containment, Escape and navigation dismissal', async ({ page }) => {
  await setup(page);
  await bar(page).focus();
  await page.keyboard.press('Enter');
  const close = page.getByRole('button', { name: 'YALLMO — Close navigation and conversations', exact: true });
  await expect(close).toBeFocused();
  await page.keyboard.press('Shift+Tab');
  await expect(page.locator('.conversation-list .session').last()).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(close).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(panel(page)).toBeHidden();
  await expect(bar(page)).toBeFocused();
  await page.keyboard.press('Space');
  await page.getByRole('link', { name: 'Blobs', exact: true }).click();
  await expect(panel(page)).toBeHidden();
  await expect(page).toHaveURL(/#\/blobs$/);
});

test('floating top-left trigger follows bar visibility and restores focus without scrolling', async ({ page }) => {
  await setup(page);
  // Reproduce a document viewport scrolled beyond the app header (e.g. a mobile visual viewport).
  await page.addStyleTag({ content: 'body { min-height: 200dvh; }' });
  await page.evaluate(() => window.scrollTo(0, 100));
  await expect(floating(page)).toBeVisible();
  const box = await floating(page).boundingBox();
  expect(box.x).toBeLessThan(30);
  expect(box.y).toBeLessThan(30);
  await floating(page).click();
  await expect(panel(page)).toBeVisible();
  await page.getByRole('button', { name: 'YALLMO — Close navigation and conversations', exact: true }).click();
  await expect(floating(page)).toBeVisible();
  await expect(floating(page)).toBeFocused();
  expect(await page.evaluate(() => window.scrollY)).toBe(100);
  await page.evaluate(() => window.scrollTo(0, 0));
  await expect(floating(page)).toBeHidden();
  await expect(bar(page)).toBeInViewport();
});

test('desktop sidebar stays inline and resizing an open drawer clears modality', async ({ page }) => {
  await setup(page, { width: 1200, height: 800 });
  await expect(panel(page)).toBeVisible();
  await expect(panel(page)).not.toHaveAttribute('popover');
  await expect(panel(page)).not.toHaveAttribute('role');
  await expect(bar(page)).toBeHidden();
  await expect(floating(page)).toBeHidden();
  await expect(page.getByRole('button', { name: 'YALLMO — Close navigation and conversations', exact: true })).toBeHidden();
  await page.setViewportSize({ width: 390, height: 640 });
  await bar(page).click();
  await expect.poll(() => isOpen(page)).toBe(true);
  await page.setViewportSize({ width: 1200, height: 800 });
  await expect(panel(page)).toBeVisible();
  await expect(panel(page)).not.toHaveAttribute('popover');
  await expect(panel(page)).not.toHaveAttribute('aria-modal');
  await expect(page.locator('.main-column')).not.toHaveAttribute('inert');
  await page.setViewportSize({ width: 390, height: 640 });
  await expect(panel(page)).toBeHidden();
  await bar(page).click();
  await page.getByRole('button', { name: 'YALLMO — Close navigation and conversations', exact: true }).click();
  await expect(panel(page)).toBeHidden();
});

// Headless browsers do not open an OS keyboard. Model its VisualViewport changes
// independently of layout size/scroll, which the previous window-scroll test missed.
test('keyboard panning reveals the menu in the visual viewport without moving the draft', async ({ page }) => {
  await mockVisualViewport(page);
  await setup(page);
  const composer = page.locator('#chat-composer');
  await composer.fill('Draft stays here when the keyboard opens');
  await page.evaluate(() => window.setTestVisualViewport({ offsetTop: 180, height: 300 }));
  // The bar is still inside the layout viewport: only the visual viewport moved.
  await expect(bar(page)).toBeInViewport();
  await expect(floating(page)).toBeVisible();
  await expect.poll(async () => (await floating(page).boundingBox()).y).toBeGreaterThan(180);
  const icon = await floating(page).boundingBox();
  expect(icon.y + icon.height).toBeLessThan(480);
  await expect(composer).toHaveValue('Draft stays here when the keyboard opens');
  await expect(composer).toBeFocused();
  expect(await page.evaluate(() => scrollY)).toBe(0);

  await floating(page).click();
  await expect(panel(page)).toBeVisible();
  let drawer = await panel(page).boundingBox();
  expect(drawer.y).toBe(180);
  expect(drawer.height).toBe(300);
  await panel(page).evaluate(element => { element.scrollTop = element.scrollHeight; });
  const last = await page.locator('.conversation-list .session').last().boundingBox();
  expect(last.y).toBeGreaterThanOrEqual(drawer.y);
  expect(last.y + last.height).toBeLessThanOrEqual(drawer.y + drawer.height);

  // Further keyboard panning/zoom can change both offsets while the drawer is open.
  await page.evaluate(() => window.setTestVisualViewport({ offsetTop: 210, offsetLeft: 12, width: 360, height: 260 }, 'scroll'));
  await expect.poll(async () => (await panel(page).boundingBox()).y).toBe(210);
  drawer = await panel(page).boundingBox();
  expect(drawer.x).toBe(12);
  expect(drawer.height).toBe(260);
  expect(drawer.width).toBeLessThan(360);
  await page.touchscreen.tap(375, 300);
  await expect(panel(page)).toBeHidden();
  await expect(floating(page)).toBeFocused();

  // Closing the keyboard returns the usual top-bar trigger without losing the draft.
  await page.evaluate(() => window.setTestVisualViewport({}));
  await expect(floating(page)).toBeHidden();
  await expect(composer).toHaveValue('Draft stays here when the keyboard opens');
  expect(await page.evaluate(() => scrollY)).toBe(0);
});

test('keyboard resize alone keeps the bar trigger and fits an open drawer above the keyboard', async ({ page }) => {
  await mockVisualViewport(page);
  await setup(page);
  await bar(page).click();
  await page.evaluate(() => window.setTestVisualViewport({ height: 280 }));
  await expect.poll(async () => (await panel(page).boundingBox()).height).toBe(280);
  await page.getByRole('button', { name: 'YALLMO — Close navigation and conversations', exact: true }).click();
  await expect(floating(page)).toBeHidden();
  await expect(bar(page)).toBeFocused();
});

test('navigation still works when VisualViewport is unavailable', async ({ page }) => {
  await page.addInitScript(() => Object.defineProperty(window, 'visualViewport', { value: undefined }));
  await setup(page);
  await bar(page).click();
  await expect(panel(page)).toBeVisible();
  await page.touchscreen.tap(380, 300);
  await expect(panel(page)).toBeHidden();
  await expect(bar(page)).toBeFocused();
});
