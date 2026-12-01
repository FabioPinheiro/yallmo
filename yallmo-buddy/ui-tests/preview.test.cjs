'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { chromium } = require('../../web-harness/vite/node_modules/playwright');
(async () => {
  const browser = await chromium.launch({ headless: true,
    ...(process.env.YALLMO_BUDDY_CHROMIUM ? { executablePath: process.env.YALLMO_BUDDY_CHROMIUM } : {}) });
  try {
    const page = await browser.newPage({ viewport: { width: 1280, height: 960 } });
    const errors = []; page.on('pageerror', error => errors.push(error.message));
    const url = pathToFileURL(path.resolve(__dirname, '../preview.html')).href;
    let starts = 0, finishes = 0;
    await page.routeWebSocket('ws://localhost:6006/stream', ws => {
      ws.onMessage(data => {
        const message = JSON.parse(data);
        if (message.type === 'start') {
          starts++;
          assert.equal(message.version, 1); assert.equal(message.config.format, 'pcm16le-mono-16000');
          ws.send(JSON.stringify({ type: 'ready', version: 1, language: 'en', format: 'pcm16le-mono-16000' }));
        } else if (message.type === 'finish') {
          finishes++; ws.send(JSON.stringify({ type: 'completed', sequence: 1 }));
        } else assert.fail('The preview must never send microphone audio');
      });
    });
    await page.goto(url);
    assert(await page.getByText('UI preview', { exact: true }).isVisible());
    assert(await page.getByText('YallmoBuddy', { exact: true }).isVisible());
    assert((await page.title()).startsWith('YallmoBuddy'));
    assert(await page.locator('.brand-mark').evaluate(image => image.complete && image.naturalWidth > 0));
    assert(await page.getByRole('button', { name: 'Record in native app' }).isDisabled());
    assert.equal(await page.locator('#count').textContent(), '0');
    await page.getByRole('button', { name: 'Load sample history' }).click();
    assert.equal(await page.locator('.history-item').count(), 3);
    await page.getByRole('searchbox', { name: 'Search transcripts' }).fill('ligação');
    assert.equal(await page.locator('.history-item').count(), 1);
    await page.getByRole('button', { name: 'Portuguese note', exact: true }).click();
    assert((await page.locator('#transcript').textContent()).includes('ligação'));
    await page.getByRole('searchbox', { name: 'Search transcripts' }).fill('');
    const settingsButton = page.getByRole('button', { name: 'Connection settings' });
    assert.equal(await settingsButton.getAttribute('commandfor'), 'settings');
    assert.equal(await settingsButton.getAttribute('command'), 'show-modal');
    assert(await settingsButton.evaluate(button => button.onclick === null));
    await settingsButton.click();
    assert(await page.locator('#settings').evaluate(dialog => dialog.matches(':modal')));
    await page.getByRole('button', { name: 'Cancel', exact: true }).click();
    assert.equal(await page.locator('#settings').isVisible(), false);
    assert(await settingsButton.evaluate(button => button === document.activeElement));
    await settingsButton.focus();
    await page.keyboard.press('Enter');
    assert(await page.locator('#settings').evaluate(dialog => dialog.matches(':modal')));
    await page.keyboard.press('Escape');
    assert.equal(await page.locator('#settings').isVisible(), false);
    assert(await settingsButton.evaluate(button => button === document.activeElement));
    await settingsButton.click();
    await page.locator('#endpoint').fill('ws://remote.example/stream');
    await page.getByRole('button', { name: 'Apply', exact: true }).click();
    assert(await page.locator('dialog').isVisible());
    await page.locator('#endpoint').fill('ws://localhost:6006/stream');
    await page.getByRole('button', { name: 'Apply', exact: true }).click();
    assert.equal(await page.locator('dialog').isVisible(), false);
    await page.getByRole('button', { name: 'Test connection', exact: false }).click();
    await page.getByText('Protocol verified', { exact: true }).waitFor();
    assert.equal(starts, 1); assert.equal(finishes, 1);
    assert(await page.getByText('No audio was captured, saved or typed.', { exact: false }).isVisible());
    // A separate page tests failure without a running container or any real connection.
    const failed = await browser.newPage();
    await failed.routeWebSocket('ws://localhost:6006/stream', ws => ws.close());
    await failed.goto(url);
    await failed.getByRole('button', { name: 'Test connection', exact: false }).click();
    await failed.getByText('Disconnected', { exact: true }).waitFor();
    assert(await failed.getByRole('button', { name: 'Test connection', exact: false }).isEnabled());
    await failed.close();
    await page.getByRole('button', { name: 'Live workspace', exact: false }).click();
    await page.setViewportSize({ width: 390, height: 844 });
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    assert.deepEqual(errors, []);
    if (process.env.YALLMO_BUDDY_PREVIEW_SCREENSHOT) {
      await page.setViewportSize({ width: 1280, height: 960 });
      await page.screenshot({ path: process.env.YALLMO_BUDDY_PREVIEW_SCREENSHOT, fullPage: true });
    }
    console.log('Preview checks passed: empty state, sample history/search, declarative settings dialog/keyboard/focus/validation, mocked protocol success/failure, mobile layout, no page errors.');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
