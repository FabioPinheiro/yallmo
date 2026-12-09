import { test, expect } from '@playwright/test';
import { setup } from './settings-fixture.js';
import { openSettings, closeSettings, settingsPanel } from './settings-helpers.js';

test('settings is a closed-by-default native overlay with the approved section order', async ({ page }) => {
  await setup(page, { width: 1200, height: 800 });
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.locator('.toolbar #configured-agent, .toolbar #auto-read, .toolbar #username, .toolbar #reconnect, .floating-agent')).toHaveCount(0);
  await openSettings(page);
  await expect(settingsPanel(page)).toHaveAttribute('closedby', 'any');
  await expect(page.locator('#settings-drawer')).not.toHaveAttribute('role');
  await expect(page.locator('#settings-drawer')).not.toHaveAttribute('aria-modal');
  expect(await settingsPanel(page).evaluate(element => element.matches(':modal'))).toBe(true);
  await expect(settingsPanel(page).getByRole('heading', { level: 2 })).toHaveText([
    'Agent', 'Live dictation', 'Playback', 'Connection', 'Interface', 'Account',
  ]);
  const box = await settingsPanel(page).boundingBox();
  expect(box.width).toBe(360);
  expect(box.x + box.width).toBe(1200);
  await expect(page.getByRole('button', { name: 'Close settings', exact: true })).toBeFocused();
  await page.locator('#configured-agent').selectOption('alternate');
  await page.locator('.debug-toggle').click();
  await closeSettings(page);
  await expect(page.locator('#open-settings')).toBeFocused();
  await openSettings(page);
  await expect(page.locator('#configured-agent')).toHaveValue('alternate');
  await expect(page.locator('.debug-toggle')).toHaveAttribute('aria-pressed', 'true');
  await page.keyboard.press('Escape');
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.locator('#open-settings')).toBeFocused();
});

test('native focus containment and modal Escape do not invoke application navigation shortcuts', async ({ page }) => {
  await setup(page);
  await openSettings(page);
  const close = page.getByRole('button', { name: 'Close settings', exact: true });
  await close.focus();
  // Native modality prevents focus entering the background; browser chrome may
  // participate at the document's tab-cycle edge, so do not impose a custom wrap.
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

test('light-dismiss fallback distinguishes panel padding and selection drags from outside taps', async ({ page }) => {
  await page.addInitScript(() => { delete HTMLDialogElement.prototype.closedBy; });
  await setup(page);
  await openSettings(page);
  // Force only the fallback path, even when the test browser supports the attribute.
  await settingsPanel(page).evaluate(element => element.removeAttribute('closedby'));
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

test('desktop and mobile resize keep settings open, adapt to the viewport and preserve the draft', async ({ page }) => {
  await setup(page, { width: 1200, height: 800 });
  await page.locator('#chat-composer').fill('unsubmitted draft');
  await openSettings(page);
  await page.setViewportSize({ width: 320, height: 480 });
  await expect(settingsPanel(page)).toBeVisible();
  let box = await settingsPanel(page).boundingBox();
  expect(box.width).toBeLessThanOrEqual(288);
  expect(box.x + box.width).toBeCloseTo(320);
  await page.evaluate(() => window.setTestVisualViewport({ offsetTop: 150, height: 250 }));
  await expect.poll(async () => (await settingsPanel(page).boundingBox()).height).toBe(250);
  await page.evaluate(() => window.setTestVisualViewport({}));
  await page.setViewportSize({ width: 1200, height: 800 });
  await expect.poll(async () => (await settingsPanel(page).boundingBox()).width).toBe(360);
  await closeSettings(page);
  await expect(page.locator('#chat-composer')).toHaveValue('unsubmitted draft');
});
