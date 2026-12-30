import { test, expect } from '@playwright/test';
import { setup } from './settings-fixture.js';
import { openSettings, closeSettings, settingsPanel, selectAgent } from './settings-helpers.js';

test.use({ hasTouch: true });
const liveAnchor = page => page.locator('.floating-live');
const settingsAnchor = page => page.locator('.floating-settings');
const preview = page => page.getByRole('region', { name: 'Live dictation preview', exact: true });
async function keyboard(page) {
  await page.evaluate(() => window.setTestVisualViewport({ offsetTop: 250, height: 300 }));
  await expect(settingsAnchor(page)).toHaveClass(/is-floating/);
}

test('mobile composer grows to six lines, keeps warnings visible and remembers the usage toggle', async ({ page }) => {
  await setup(page, { live: false });
  const editor = page.locator('#chat-composer');
  const usage = page.getByRole('button', { name: 'Token usage' });
  const footer = page.locator('.usage-footer');
  await expect(editor).toHaveAttribute('placeholder', 'Write a message…');
  await expect(footer).toBeHidden();
  await expect(usage).toHaveAttribute('aria-expanded', 'false');
  const height = async () => (await editor.boundingBox()).height;
  const compact = await height();
  await editor.fill('one\ntwo\nthree');
  await expect(page.locator('.agent-warning')).toBeVisible();
  expect(await height()).toBeGreaterThan(compact);
  await editor.fill('line\n'.repeat(5) + 'six');
  const six = await height();
  await editor.fill('line\n'.repeat(20));
  expect(await height()).toBeCloseTo(six, 0);
  expect(await editor.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true);
  expect((await page.locator('.composer-input').boundingBox()).height).toBeCloseTo(six, 0);
  await editor.clear();
  expect(await height()).toBe(compact);
  await usage.tap();
  await expect(editor).toBeFocused();
  expect(await height()).toBe(compact);
  await expect(usage).toHaveAttribute('aria-expanded', 'true');
  await expect(footer).toBeVisible();
  await page.evaluate(() => { location.hash = '#/scalamode'; });
  await expect(editor).toHaveCount(0);
  await page.evaluate(() => { location.hash = '#/chat'; });
  await expect(footer).toBeVisible();
  await usage.press('Enter');
  await expect(footer).toBeHidden();
  expect(await height()).toBe(compact);
  await page.setViewportSize({ width: 1200, height: 800 });
  await expect(footer).toBeVisible();
  await expect(editor).toHaveAttribute('placeholder', /Enter to send/);
  await expect(page.locator('.composer-grip')).toBeVisible();
  await expect(usage).toBeHidden();
});

test('the mobile grip shares the composer edge without reserving a toolbar row', async ({ page }) => {
  await setup(page, { width: 320, live: false });
  const editor = await page.locator('#chat-composer').boundingBox();
  const grip = page.locator('.composer-grip');
  const gripBox = await grip.boundingBox();
  const row = await page.locator('.composer-input').boundingBox();
  const composer = await page.locator('.composer').boundingBox();
  const send = await page.getByRole('button', { name: 'Send', exact: true }).boundingBox();
  expect(composer.height - row.height).toBeLessThanOrEqual(20);
  expect(gripBox.height).toBeGreaterThanOrEqual(24);
  expect(gripBox.y).toBeLessThan(composer.y);
  expect(gripBox.y + gripBox.height).toBeLessThan(editor.y + 10);
  expect(await grip.evaluate(el => getComputedStyle(el, '::before').height)).toBe('3px');
  expect(editor.width).toBeGreaterThan(225);
  expect(send.x - (editor.x + editor.width)).toBeLessThan(8);
  await expect(page.locator('.composer-input button')).toHaveCount(1);
  expect(send.x + send.width).toBeLessThan(320);
});

test('desktop drafts grow and the edge grip resizes past the old 200px cap', async ({ page }) => {
  await setup(page, { width: 1200, height: 900, live: false });
  await selectAgent(page, 'assistant');
  const editor = page.locator('#chat-composer');
  const grip = page.locator('.composer-grip');
  const height = async () => (await editor.boundingBox()).height;
  const compact = await height();
  await editor.fill(Array(10).fill('line').join('\n'));
  const ten = await height();
  expect(ten).toBeGreaterThan(compact + 100);
  await editor.fill(Array(50).fill('line').join('\n'));
  expect(await height()).toBeCloseTo(ten, 0);
  expect(await editor.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true);
  await editor.fill('keep this draft');
  const { x, y, width, height: targetHeight } = await grip.boundingBox();
  await page.mouse.move(x + width / 2, y + targetHeight / 2);
  await page.mouse.down();
  await page.mouse.move(x + width / 2, y + targetHeight / 2 - 190, { steps: 6 });
  await page.mouse.up();
  await expect.poll(height).toBeCloseTo(compact + 190, 0);
  expect(await height()).toBeGreaterThan(200);
  await expect(editor).toBeFocused();
  await grip.press('ArrowDown');
  await expect.poll(height).toBeCloseTo(compact + 166, 0);
  await expect(editor).toHaveValue('keep this draft');
  await grip.click();
  await grip.click();
  await expect.poll(height).toBeGreaterThan(540); // More than 60% of the 900px viewport.
  await page.setViewportSize({ width: 390, height: 800 });
  await expect(editor).toHaveAttribute('placeholder', 'Write a message…');
  await expect.poll(height).toBe(48);
  await expect(editor).toHaveValue('keep this draft');
});

test('swiping the mobile grip resizes the editor and reveals or hides usage', async ({ page }) => {
  await setup(page, { live: false });
  await selectAgent(page, 'assistant');
  const editor = page.locator('#chat-composer');
  const grip = page.locator('.composer-grip');
  const footer = page.locator('.usage-footer');
  const client = await page.context().newCDPSession(page);
  async function swipe(target, dx, dy) {
    const { x, y, width, height } = await target.boundingBox();
    const point = { x: x + width / 2, y: y + height / 2 };
    await client.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [point] });
    await client.send('Input.dispatchTouchEvent', {
      type: 'touchMove', touchPoints: [{ x: point.x + dx, y: point.y + dy }],
    });
    await client.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
  }
  await editor.fill('keep this draft');
  const initial = await editor.boundingBox();
  await expect(footer).toBeHidden();
  await swipe(grip, 80, 5);
  await expect(footer).toBeHidden();
  expect((await editor.boundingBox()).height).toBe(initial.height);
  await swipe(grip, 0, -90);
  await expect(footer).toBeVisible();
  await expect(grip).toHaveAttribute('aria-expanded', 'true');
  await expect.poll(async () => (await editor.boundingBox()).height).toBeCloseTo(initial.height + 90, 0);
  const resized = await editor.boundingBox();
  await expect(editor).toBeFocused();
  await editor.fill('next draft');
  expect((await editor.boundingBox()).height).toBe(resized.height);
  await swipe(grip, 0, 100);
  await expect(footer).toBeHidden();
  await expect(grip).toHaveAttribute('aria-expanded', 'false');
  await expect(editor).toBeFocused();
  await expect.poll(async () => (await editor.boundingBox()).height).toBe(initial.height);
  await swipe(grip, 0, -300);
  await expect(footer).toBeVisible();
  await expect.poll(async () => (await editor.boundingBox()).height).toBeGreaterThan(resized.height);
  await keyboard(page);
  const panel = await page.locator('.composer').boundingBox();
  expect(panel.height).toBeGreaterThan(180); // Explicit expansion is no longer capped at 60%.
  expect(panel.height).toBeLessThanOrEqual(300 - 48);
  expect(panel.y + panel.height).toBeCloseTo(550, 0);
  const send = await page.locator('.composer-send').boundingBox();
  const input = await editor.boundingBox();
  expect(input.y + input.height).toBeCloseTo(send.y + send.height, 0);
  expect(send.y + send.height).toBeLessThanOrEqual(550);
  await grip.press('ArrowDown');
  expect((await editor.boundingBox()).height).toBeLessThan(input.height);
  await expect(editor).toHaveValue('next draft');
});

for (const width of [320, 390, 640]) {
  test(`keyboard-open quick actions and right settings drawer fit ${width}px`, async ({ page }) => {
    await setup(page, { width });
    await selectAgent(page, 'assistant');
    await page.locator('#chat-composer').fill('keep this draft');
    await keyboard(page);
    const controls = ['.sidebar-floating-toggle', '#live-dictation', '#open-settings'];
    let right = 0;
    for (const selector of controls) {
      const box = await page.locator(selector).boundingBox();
      expect(box.width).toBeGreaterThanOrEqual(44);
      expect(box.height).toBeGreaterThanOrEqual(44);
      expect(box.x).toBeGreaterThanOrEqual(right);
      expect(box.x + box.width).toBeLessThan(width);
      expect(box.y).toBeGreaterThanOrEqual(250);
      expect(box.y + box.height).toBeLessThan(550);
      right = box.x + box.width;
    }
    await expect(page.locator('.floating-agent')).toHaveCount(0);
    await openSettings(page);
    const box = await settingsPanel(page).boundingBox();
    expect(box.x).toBeGreaterThan(0);
    expect(box.x + box.width).toBeCloseTo(width);
    expect(box.y).toBe(250);
    expect(box.height).toBe(300);
    expect(box.width).toBeLessThanOrEqual(width * .9);
    await page.locator('#configured-agent').selectOption('alternate');
    await expect(page.locator('#configured-agent')).toHaveValue('alternate');
    await expect(page.locator('#chat-composer')).toHaveValue('keep this draft');
    expect(await page.evaluate(() => document.querySelector('#configured-agent') === window.originalAgentPicker)).toBe(true);
    expect(await page.evaluate(() => document.querySelector('#live-dictation') === window.originalLiveToggle)).toBe(true);
    // One scroll container for all settings, including the full transcript preview.
    const scrolling = await settingsPanel(page).evaluate(element => ({
      overflow: element.scrollHeight > element.clientHeight,
      previewOverflow: getComputedStyle(element.querySelector('.live-voice-preview')).overflowY,
    }));
    expect(scrolling.overflow).toBe(true);
    expect(scrolling.previewOverflow).toBe('visible');
    await page.getByRole('button', { name: 'Log out', exact: true }).scrollIntoViewIfNeeded();
    await expect(page.getByRole('button', { name: 'Log out', exact: true })).toBeInViewport();
    await page.touchscreen.tap(4, 300);
    await expect(settingsPanel(page)).toBeHidden();
    await expect(page.locator('#open-settings')).toBeFocused();
    await page.evaluate(() => window.setTestVisualViewport({}));
    await expect(settingsAnchor(page)).not.toHaveClass(/is-floating/);
    await expect(liveAnchor(page)).not.toHaveClass(/is-floating/);
    await openSettings(page);
    await expect(page.locator('#configured-agent')).toHaveValue('alternate');
    await closeSettings(page);
  });
}

test('quick microphone and settings share one recording; closing settings preserves capture and preview', async ({ page }) => {
  const requests = await setup(page);
  await page.locator('#chat-composer').fill('before after');
  await page.locator('#chat-composer').evaluate(element => { element.focus(); element.setSelectionRange(7, 7); });
  await keyboard(page);
  await openSettings(page);
  await page.getByLabel('Live dictation language', { exact: true }).selectOption('pt-PT');
  await closeSettings(page);
  await page.locator('#live-dictation').click();
  await expect(page.locator('#live-dictation')).toHaveAttribute('aria-pressed', 'true');
  await expect(settingsPanel(page)).toBeHidden();
  await expect(page.locator('#live-dictation')).toBeEnabled();
  await openSettings(page);
  await expect(page.locator('#live-dictation-settings')).toHaveAttribute('aria-pressed', 'true');
  await expect(preview(page)).toBeVisible();
  await expect(page.getByLabel('Live dictation language', { exact: true })).toBeDisabled();
  expect(requests.filter(request => request.method === 'audio.start')).toHaveLength(1);
  expect(requests.find(request => request.method === 'audio.start').params.language).toBe('pt-PT');
  expect(await page.evaluate(() => window.captureStarts)).toBe(1);
  await closeSettings(page);
  expect(requests.filter(request => request.method === 'audio.cancel')).toHaveLength(0);
  expect(requests.filter(request => request.method === 'audio.finish')).toHaveLength(0);
  await page.locator('#live-dictation').click();
  await expect(page.locator('#chat-composer')).toHaveValue(/before synthetic live transcript/);
  expect(requests.filter(request => request.method === 'audio.finish')).toHaveLength(1);
  expect(requests.filter(request => request.method === 'turn.submit')).toHaveLength(0);
  expect(await page.evaluate(() => window.captureStops)).toBe(1);
  await openSettings(page);
  await expect(preview(page)).toContainText('synthetic live transcript');
  await expect(page.locator('#live-dictation-settings')).toHaveAttribute('aria-pressed', 'false');
  await expect(page.locator('#live-dictation-preview')).toHaveCount(1);
  await closeSettings(page);
});

test('transcription-agent selection and cancel are available in settings', async ({ page }) => {
  const requests = await setup(page, { multipleTranscribers: true });
  await keyboard(page);
  await expect(page.locator('#live-dictation')).toBeDisabled();
  await openSettings(page);
  await page.getByLabel('Live transcription agent', { exact: true }).selectOption('other-transcriber');
  await expect(page.getByLabel('Live dictation language', { exact: true })).toHaveValue('pt-PT');
  await page.locator('#live-dictation-settings').click();
  await expect(page.locator('#live-dictation-settings')).toHaveAttribute('aria-pressed', 'true');
  await page.getByRole('button', { name: 'Cancel live dictation', exact: true }).click();
  await expect(page.locator('#live-dictation-settings')).toHaveAttribute('aria-pressed', 'false');
  expect(requests.filter(request => request.method === 'audio.cancel')).toHaveLength(1);
});

test('unavailable dictation is hidden and unsupported capture remains disabled', async ({ page }) => {
  await setup(page, { live: false });
  await keyboard(page);
  await expect(liveAnchor(page)).toBeHidden();
  await openSettings(page);
  await expect(page.getByRole('heading', { name: 'Live dictation', exact: true })).toBeHidden();
  await expect(page.locator('#configured-agent')).toBeVisible();
});

test('unsupported microphone leaves its settings accessible but cannot start capture', async ({ page }) => {
  const requests = await setup(page, { supported: false });
  await keyboard(page);
  await expect(page.locator('#live-dictation')).toBeDisabled();
  await openSettings(page);
  await expect(preview(page)).toBeHidden();
  await expect(page.locator('#live-dictation-settings')).toBeDisabled();
  expect(requests.filter(request => request.method === 'audio.start')).toHaveLength(0);
});

test('recording survives drawer changes and returning to inline controls', async ({ page }) => {
  const requests = await setup(page);
  await page.locator('#chat-composer').fill('retained draft ');
  await page.locator('#live-dictation').click();
  await expect(page.locator('#live-dictation')).toBeEnabled();
  await keyboard(page);
  await page.locator('.sidebar-floating-toggle').click();
  await expect(page.locator('.main-column')).toHaveAttribute('inert');
  expect(await page.locator('#live-dictation').evaluate(element => {
    element.focus({ preventScroll: true }); return document.activeElement === element;
  })).toBe(false);
  await page.touchscreen.tap(380, 300);
  await expect(page.locator('#sidebar-content')).toBeHidden();
  await openSettings(page);
  await closeSettings(page);
  await page.evaluate(() => window.setTestVisualViewport({}));
  await expect(liveAnchor(page)).not.toHaveClass(/is-floating/);
  await expect(page.locator('#live-dictation')).toHaveAttribute('aria-pressed', 'true');
  expect(requests.filter(request => request.method === 'audio.start')).toHaveLength(1);
  expect(await page.evaluate(() => window.captureStarts)).toBe(1);
  await page.locator('#live-dictation').click();
  await expect(page.locator('#chat-composer')).toHaveValue(/synthetic live transcript/);
  expect(requests.filter(request => request.method === 'turn.submit')).toHaveLength(0);
});

async function expectFloating(page, active) {
  await expect(page.locator('.sidebar-floating-toggle'))[active ? 'toBeVisible' : 'toBeHidden']();
  for (const control of [liveAnchor(page), settingsAnchor(page)]) {
    if (active) await expect(control).toHaveClass(/is-floating/);
    else await expect(control).not.toHaveClass(/is-floating/);
  }
}

test('all floating actions follow the page top, not individual toolbar visibility', async ({ page }) => {
  await setup(page);
  await expectFloating(page, false);
  const header = await page.locator('.sidebar-bar').boundingBox();
  // Partial top-bar clipping is not enough: all floating actions remain off.
  await page.evaluate(top => window.setTestVisualViewport({ offsetTop: top, height: 300 }), header.y + header.height / 2);
  await expectFloating(page, false);
  // The merged brand/toolbar row leaves the visible screen as one unit.
  await page.evaluate(() => window.setTestVisualViewport({
    offsetTop: document.querySelector('.sidebar-bar').getBoundingClientRect().bottom + 1, height: 300,
  }));
  await expectFloating(page, true);
  await page.evaluate(top => window.setTestVisualViewport({ offsetTop: top, height: 300 }), header.y + header.height - 1);
  await expectFloating(page, false);
  await page.evaluate(() => window.setTestVisualViewport({}));
  await expectFloating(page, false);
});

test('keyboard resize and horizontal clipping at the top never enable floating actions', async ({ page }) => {
  await setup(page);
  // Make the toolbar controls lie below the reduced viewport, with the brand bar visible.
  await page.evaluate(() => window.setTestVisualViewport({ height: 48 }));
  await expectFloating(page, false);
  await page.evaluate(() => window.setTestVisualViewport({ offsetLeft: 100, width: 250 }));
  await expectFloating(page, false);
  await page.evaluate(() => window.setTestVisualViewport({}));
  await expectFloating(page, false);
});

test('scrolling away and back toggles all floating controls without replacing them', async ({ page }) => {
  await setup(page);
  await page.addStyleTag({ content: 'body { min-height: 200dvh; }' });
  await expectFloating(page, false);
  await page.evaluate(() => window.scrollTo(0, 100));
  await expectFloating(page, true);
  await page.evaluate(() => window.scrollTo(0, 0));
  await expectFloating(page, false);
  expect(await page.evaluate(() => document.querySelector('#live-dictation') === window.originalLiveToggle)).toBe(true);
  await page.setViewportSize({ width: 1200, height: 800 });
  await page.evaluate(() => window.scrollTo(0, 100));
  await expectFloating(page, false);
});

for (const width of [320, 390, 640]) {
  test(`brand, current view and quick actions share one mobile header at ${width}px`, async ({ page }) => {
    await setup(page, { width });
    const brand = await page.locator('.sidebar-bar').boundingBox();
    const toolbar = await page.locator('.toolbar-context').boundingBox();
    const view = await page.locator('.toolbar-context').boundingBox();
    const microphone = await page.locator('#live-dictation').boundingBox();
    const settings = await page.locator('#open-settings').boundingBox();
    const content = await page.locator('.content-area').boundingBox();
    expect(brand.y).toBeCloseTo(toolbar.y, 1);
    expect(Math.abs(brand.y + brand.height - toolbar.y - toolbar.height)).toBeLessThanOrEqual(1.1);
    expect(brand.x + brand.width).toBeCloseTo(toolbar.x, 1);
    expect(view.x + view.width / 2).toBeCloseTo(width / 2, 1);
    expect(view.x).toBeGreaterThanOrEqual(brand.x + brand.width);
    expect(view.x + view.width).toBeLessThanOrEqual(microphone.x);
    expect(microphone.x + microphone.width).toBeLessThanOrEqual(settings.x);
    expect(microphone.y).toBeCloseTo(settings.y, 1);
    await expect(page.locator('.toolbar-context')).toHaveText('New conversation');
    await expect(page.locator('.toolbar-context')).toHaveAttribute('title', 'New conversation');
    expect(content.y).toBeCloseTo(toolbar.y + toolbar.height, 1);
    expect(content.x).toBe(0);
    expect(content.width).toBe(width);
    expect(toolbar.height).toBeLessThan(65);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    // Actions must not bubble into the navigation opener.
    await page.locator('#open-settings').click();
    await expect(settingsPanel(page)).toBeVisible();
    await expect(page.locator('#sidebar-content')).toBeHidden();
    await closeSettings(page);
    await page.locator('.sidebar-bar').focus();
    await page.keyboard.press('Tab');
    await expect(page.locator('#live-dictation')).toBeFocused();
    await page.keyboard.press('Tab');
    await expect(page.locator('#open-settings')).toBeFocused();
    await page.locator('.sidebar-bar').click();
    await expect(page.locator('#sidebar-content')).toBeVisible();
  });
}

test('long view names wrap within the merged header without covering actions', async ({ page }) => {
  await setup(page, { width: 320 });
  await page.evaluate(() => { location.hash = '#/scalamode'; });
  await expect(page.locator('.toolbar-context')).toHaveText('Scalamode');
  const brand = await page.locator('.sidebar-bar').boundingBox();
  const toolbar = await page.locator('.toolbar-context').boundingBox();
  const title = await page.locator('.toolbar-context').boundingBox();
  const settings = await page.locator('#open-settings').boundingBox();
  expect(Math.abs(brand.y + brand.height - toolbar.y - toolbar.height)).toBeLessThanOrEqual(1.1);
  expect(title.x + title.width).toBeLessThanOrEqual(settings.x);
  expect(settings.x + settings.width).toBeLessThanOrEqual(320);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

for (const width of [390, 1200]) {
  test(`unused live preview is hidden and cancel restores the empty state at ${width}px`, async ({ page }) => {
    await setup(page, { width });
    await openSettings(page);
    await expect(page.locator('#live-dictation-preview')).toBeHidden();
    await expect(page.getByLabel('Live dictation language', { exact: true })).toBeVisible();
    await page.locator('#live-dictation-settings').click();
    await expect(preview(page)).toBeVisible();
    await page.getByRole('button', { name: 'Cancel live dictation', exact: true }).click();
    await expect(page.locator('#live-dictation-preview')).toBeHidden();
    await expect(page.locator('#live-dictation-preview')).toHaveCount(1);
  });
}

for (const width of [390, 1280]) {
  test(`compact composer and debug-only sidebar dictation at ${width}px`, async ({ page }) => {
    const requests = await setup(page, { width, batch: true });
    const composer = page.getByRole('textbox', { name: 'Message', exact: true });
    const send = page.getByRole('button', { name: 'Send', exact: true });
    const batch = page.getByRole('button', { name: 'Start dictation', exact: true });
    await expect(composer).toBeVisible();
    await expect(page.locator('.composer label')).toHaveClass('sr-only');
    await expect(page.locator('.composer-actions, .composer-buttons, .composer-feedback')).toHaveCount(0);
    await expect(page.locator('.composer .voice-controls')).toHaveCount(0);
    await composer.fill('retained draft');
    await expect(page.locator('.agent-warning')).toBeVisible();
    await expect(send).toBeDisabled();
    const inputBox = await composer.boundingBox();
    const sendBox = await send.boundingBox();
    expect(sendBox.x).toBeGreaterThan(inputBox.x + inputBox.width);
    expect(sendBox.x + sendBox.width).toBeLessThanOrEqual(width);
    expect(sendBox.y + sendBox.height / 2).toBeCloseTo(inputBox.y + inputBox.height / 2, 0);
    expect(sendBox.width).toBeGreaterThanOrEqual(44);
    expect(sendBox.height).toBeGreaterThanOrEqual(44);
    expect(inputBox.x + inputBox.width).toBeLessThanOrEqual(width);
    await openSettings(page);
    await expect(batch).toBeHidden();
    await page.getByRole('button', { name: 'DEBUG', exact: true }).click();
    await expect(batch).toBeVisible();
    await expect(settingsPanel(page).locator('.debug-dictation')).toBeVisible();
    await expect(page.getByLabel('Live dictation language', { exact: true })).toBeVisible();
    await expect(settingsPanel(page).getByText('Language', { exact: true })).toHaveCount(0);
    const liveButton = page.locator('#live-dictation-settings');
    const liveBox = await liveButton.boundingBox();
    const batchBox = await batch.boundingBox();
    expect(batchBox.width).toBeCloseTo(liveBox.width, 0);
    expect(batchBox.height).toBeCloseTo(liveBox.height, 0);
    const buttonStyle = element => {
      const style = getComputedStyle(element);
      return [style.fontSize, style.padding, style.borderRadius, style.backgroundColor];
    };
    expect(await batch.evaluate(buttonStyle)).toEqual(await liveButton.evaluate(buttonStyle));

    expect(await page.locator('.debug-dictation').evaluate(element =>
      element.previousElementSibling.classList.contains('live-voice-controls'))).toBe(true);
    await batch.click();
    await expect(page.getByRole('button', { name: 'Stop and transcribe', exact: true })).toBeVisible();
    await closeSettings(page);
    await openSettings(page);
    expect(await page.evaluate(() => window.batchStarts)).toBe(1);
    await page.getByRole('button', { name: 'Discard recording', exact: true }).click();
    expect(await page.evaluate(() => window.batchCancels)).toBe(1);
    await expect(composer).toHaveValue('retained draft');
    await page.getByRole('button', { name: 'DEBUG', exact: true }).click();
    await expect(batch).toBeHidden();
    expect(requests.filter(request => ['turn.submit', 'agents.invoke', 'blobs.upload'].includes(request.method))).toHaveLength(0);
    await closeSettings(page);
    await composer.fill('line one');
    await composer.press('Shift+Enter');
    await composer.press('l');
    await expect(composer).toHaveValue('line one\nl');
  });
}
