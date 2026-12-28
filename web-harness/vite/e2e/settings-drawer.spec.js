import { test, expect } from '@playwright/test';
import { setup } from './settings-fixture.js';
import { openSettings, closeSettings, settingsPanel } from './settings-helpers.js';

test('desktop settings is always visible beside the page without modality or dismissal controls', async ({ page }) => {
  await setup(page, { width: 1200, height: 800 });
  await expect(settingsPanel(page)).toBeVisible();
  await expect(page.getByRole('complementary', { name: 'Controls & settings', exact: true })).toBeVisible();
  await expect(settingsPanel(page)).not.toHaveAttribute('role');
  await expect(settingsPanel(page)).not.toHaveAttribute('popover');
  await expect(settingsPanel(page)).not.toHaveAttribute('aria-modal');
  await expect(page.locator('#open-settings')).toBeHidden();
  await expect(page.locator('.settings-close')).toBeHidden();
  await expect(settingsPanel(page).getByRole('heading', { level: 2 })).toHaveText([
    'New conversation', 'Controls & settings', 'Agent', 'Read aloud', 'Live dictation', 'Account test',
  ]);
  const box = await settingsPanel(page).boundingBox();
  const main = await page.locator('.main-column').boundingBox();
  expect(box.x + box.width).toBeCloseTo(1200);
  expect(main.x + main.width).toBeLessThanOrEqual(box.x);
  expect(box.height).toBe(800);
  await page.locator('#configured-agent').selectOption('alternate');
  await page.locator('.debug-toggle').click();
  await page.locator('#chat-composer').fill('page stays interactive');
  await page.keyboard.press('Escape');
  await expect(settingsPanel(page)).toBeVisible();
  await page.mouse.click(10, 10);
  await expect(settingsPanel(page)).toBeVisible();
  await expect(page.locator('#configured-agent')).toHaveValue('alternate');
  await expect(page.locator('.debug-toggle')).toHaveAttribute('aria-pressed', 'true');
});

test('mobile settings starts closed and opens as a dismissible modal drawer', async ({ page }) => {
  await setup(page);
  await expect(settingsPanel(page)).toBeHidden();
  await openSettings(page);
  await expect(settingsPanel(page)).toHaveAttribute('popover', 'auto');
  await expect(settingsPanel(page).locator('.read-aloud #auto-read')).toBeVisible();
  await expect(settingsPanel(page).locator('.read-aloud + .live-voice-controls')).toHaveCount(1);
  await expect(settingsPanel(page)).toHaveAttribute('role', 'dialog');
  await expect(settingsPanel(page)).toHaveAttribute('aria-modal', 'true');
  await expect(page.locator('.main-column')).toHaveAttribute('inert');
  await page.keyboard.press('Escape');
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.locator('#open-settings')).toBeFocused();
});

test('mobile focus containment and Escape do not invoke application navigation shortcuts', async ({ page }) => {
  await setup(page);
  await openSettings(page);
  const close = page.getByRole('button', { name: 'Close settings', exact: true });
  await close.focus();
  // The mobile drawer keeps page controls inert and keyboard focus inside settings.
  expect(await page.locator('#chat-composer').evaluate(element => {
    element.focus(); return document.activeElement === element;
  })).toBe(false);
  for (let i = 0; i < 20; i++) {
    await page.keyboard.press('Tab');
    expect(await page.evaluate(() => document.activeElement === document.body ||
      !!document.activeElement.closest('#settings-drawer'))).toBe(true);
  }
  await close.focus();
  await page.keyboard.press('3');
  await expect(page).toHaveURL(/#\/chat$/);
  await page.keyboard.press('Escape');
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.locator('#open-settings')).toBeFocused();
});

test('mobile light dismiss distinguishes panel padding and selection drags from outside taps', async ({ page }) => {
  await setup(page);
  await openSettings(page);
  const box = await settingsPanel(page).boundingBox();
  await page.mouse.click(box.x + 2, box.y + 100);
  await expect(settingsPanel(page)).toBeVisible();
  await page.mouse.move(box.x + 2, 100);
  await page.mouse.down();
  await page.mouse.move(2, 100);
  await page.mouse.up();
  await expect(settingsPanel(page)).toBeVisible();
  await page.mouse.click(2, 100);
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.locator('#open-settings')).toBeFocused();
});

test('commands open settings to reveal the selected target and command palette is not nested', async ({ page }) => {
  await setup(page);
  await page.locator('#content').focus();
  await page.keyboard.press('a');
  await expect(settingsPanel(page)).toBeVisible();
  await expect(page.locator('#configured-agent')).toBeFocused();
  await page.getByRole('button', { name: 'Open website commands and keyboard shortcuts', exact: true }).click();
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.getByRole('dialog', { name: 'Website commands', exact: true })).toBeVisible();
  await page.getByRole('textbox', { name: 'Search commands', exact: true }).fill('username');
  await page.keyboard.press('Enter');
  await expect(settingsPanel(page)).toBeVisible();
  await expect(page.locator('#username')).toBeFocused();
});

test('opening settings closes the left drawer, including from a keyboard command', async ({ page }) => {
  await setup(page);
  await page.locator('.sidebar-bar').click();
  await expect(page.locator('#sidebar-content')).toBeVisible();
  // Programmatic activation exercises the shared open path used by application commands.
  await page.locator('#open-settings').evaluate(element => element.click());
  await expect(settingsPanel(page)).toBeVisible();
  await expect(page.locator('#sidebar-content')).toBeHidden();
  await closeSettings(page);
  await page.locator('.sidebar-bar').click();
  await expect(page.locator('#sidebar-content')).toBeVisible();
  await expect(settingsPanel(page)).toBeHidden();
});

test('resizing retains settings and draft state, clears mobile modality, and closes the mobile drawer on return', async ({ page }) => {
  await setup(page, { width: 1200, height: 800 });
  await page.locator('#chat-composer').fill('unsubmitted draft');
  await page.locator('#configured-agent').selectOption('alternate');
  await page.evaluate(() => { window.originalSettings = document.querySelector('#settings-drawer'); });
  await page.setViewportSize({ width: 320, height: 480 });
  await expect(settingsPanel(page)).toBeHidden();
  await openSettings(page);
  let box = await settingsPanel(page).boundingBox();
  expect(box.width).toBeLessThanOrEqual(288);
  expect(box.x + box.width).toBeCloseTo(320);
  await page.evaluate(() => window.setTestVisualViewport({ offsetTop: 150, height: 250 }));
  await expect.poll(async () => (await settingsPanel(page).boundingBox()).height).toBe(250);
  await page.evaluate(() => window.setTestVisualViewport({}));
  await page.setViewportSize({ width: 1200, height: 800 });
  await expect(settingsPanel(page)).toBeVisible();
  await expect(settingsPanel(page)).not.toHaveAttribute('aria-modal');
  await expect(settingsPanel(page)).not.toHaveAttribute('role');
  await expect(settingsPanel(page)).not.toHaveAttribute('popover');
  await expect(page.locator('.main-column')).not.toHaveAttribute('inert');
  await expect(page.locator('.app-sidebar')).not.toHaveAttribute('inert');
  await expect(page.locator('#configured-agent')).toHaveValue('alternate');
  await expect(page.locator('#chat-composer')).toHaveValue('unsubmitted draft');
  expect(await page.evaluate(() => document.querySelector('#settings-drawer') === window.originalSettings &&
    document.querySelector('#configured-agent') === window.originalAgentPicker)).toBe(true);
  await page.locator('#chat-composer').focus();
  await expect(page.locator('#chat-composer')).toBeFocused();
  await page.setViewportSize({ width: 390, height: 640 });
  await expect(settingsPanel(page)).toBeHidden();
  await openSettings(page);
  await expect(page.locator('#configured-agent')).toHaveValue('alternate');
  await closeSettings(page);
});

for (const width of [701, 900, 1440]) {
  test(`desktop columns and settings fit without page overflow at ${width}px`, async ({ page }) => {
    await setup(page, { width, height: 800 });
    const left = await page.locator('.app-sidebar').boundingBox();
    const main = await page.locator('.main-column').boundingBox();
    const right = await settingsPanel(page).boundingBox();
    expect(left.x + left.width).toBeLessThanOrEqual(main.x);
    expect(main.x + main.width).toBeLessThanOrEqual(right.x);
    expect(main.width).toBeGreaterThan(0);
    expect(right.x + right.width).toBeCloseTo(width);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await expect(page.locator('#open-settings')).toBeHidden();
  });
}

test('recording survives desktop/mobile layout switches with the same controls and preview', async ({ page }) => {
  const requests = await setup(page, { width: 1200, height: 800 });
  await page.locator('#chat-composer').fill('retained draft ');
  await page.locator('#live-dictation-settings').click();
  await expect(page.locator('#live-dictation-settings')).toHaveAttribute('aria-pressed', 'true');
  await page.setViewportSize({ width: 390, height: 640 });
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.locator('#live-dictation')).toHaveAttribute('aria-pressed', 'true');
  await openSettings(page);
  await page.setViewportSize({ width: 1200, height: 800 });
  await expect(settingsPanel(page)).toBeVisible();
  expect(await page.evaluate(() => window.captureStarts)).toBe(1);
  expect(requests.filter(request => request.method === 'audio.start')).toHaveLength(1);
  await page.locator('#live-dictation-settings').click();
  await expect(page.locator('#chat-composer')).toHaveValue(/retained draft.*synthetic live transcript/);
  await expect(page.locator('#live-dictation-preview')).toContainText('synthetic live transcript');
});

test('connection and interface actions share one stack and account includes the username', async ({ page }) => {
  await setup(page, { width: 1200, height: 800 });
  const panel = settingsPanel(page);
  for (const name of ['Connection', 'Development', 'Interface']) {
    await expect(panel.getByRole('heading', { name, exact: true })).toHaveCount(0);
  }
  await expect(panel.locator('.settings-actions > button')).toHaveText([
    'Reconnect', 'DEBUG', 'NORMAL · ?: commands',
  ]);
  await expect(panel.locator('.settings-actions .settings-section')).toHaveCount(0);
  await expect(panel.getByRole('heading', { name: 'Account test', exact: true })).toBeVisible();
  await expect(panel.locator('#username')).toHaveText('test');
  await expect(panel).not.toContainText('Signed in as');
});

for (const width of [320, 390, 701, 1200]) {
  test(`settings suppresses horizontal edge bounce but still scrolls vertically at ${width}px`, async ({ page }) => {
    await setup(page, { width, height: 480 });
    await openSettings(page);
    const panel = settingsPanel(page);
    await expect(panel).toHaveCSS('overscroll-behavior-x', 'none');
    await expect(panel).toHaveCSS('overscroll-behavior-y', 'contain');
    await expect(panel).toHaveCSS('overflow-y', 'auto');
    expect(await panel.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
    const before = await panel.boundingBox();
    await panel.hover();
    await page.mouse.wheel(250, 0);
    await expect.poll(() => panel.evaluate(element => element.scrollLeft)).toBe(0);
    expect(await panel.boundingBox()).toEqual(before);
    await page.getByRole('button', { name: 'Log out', exact: true }).scrollIntoViewIfNeeded();
    await expect.poll(() => panel.evaluate(element => element.scrollTop)).toBeGreaterThan(0);
  });
}
