import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { mermaidRendererPlugin } from '../mermaid-renderer-plugin.js';

import { setup, openDiagram, id, source, flowchart, fence } from './fixtures/mermaid-harness.js';

for (const view of ['chat', 'graph']) {
  test(`${view}: SVG-only preview opens fullscreen on click, with only X to close`, async ({ page }) => {
    const { card, externalRequests } = await setup(page, view);
    await expect(card.locator('figure iframe')).toHaveCount(2);
    await expect(card.locator('figure img, figure button, figure svg')).toHaveCount(0);
    await expect(card.locator('.mermaid-diagram-error')).toHaveCount(2);
    await expect(card.locator('.markdown-view > pre').last()).toContainText('X-->Y');
    const dialog = await openDiagram(page, card);
    await expect(dialog.getByRole('button')).toHaveCount(1);
    await expect(dialog.getByRole('button', { name: 'Close diagram' })).toBeFocused();
    await expect(dialog.locator('img, nav, [aria-pressed], .mermaid-diagram-controls')).toHaveCount(0);
    const bounds = await dialog.boundingBox();
    expect(bounds.width).toBe(1200); expect(bounds.height).toBe(900);
    await dialog.getByRole('button', { name: 'Close diagram' }).click();
    await expect(dialog).not.toBeVisible();
    await expect(dialog.locator('iframe')).toHaveCount(0);
    const preview = card.locator('.mermaid-diagram-preview').first();
    await expect(preview).toBeFocused();
    await page.keyboard.press('Enter');
    await expect(dialog).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(dialog).not.toBeVisible();
    expect(externalRequests).toEqual([]);
    expect(await page.evaluate(() => window.diagramUrls)).toEqual([]);
  });
}

test('desktop non-text drag pans; text drag selects/copies without changing navigation', async ({ page, context }) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write']);
  const { card } = await setup(page, 'chat');
  const dialog = await openDiagram(page, card);
  const frame = dialog.locator('iframe').contentFrame();
  const svg = frame.locator('body > svg');
  const viewBox = () => svg.getAttribute('viewBox');
  const label = frame.locator('text').filter({ hasText: /^Start$/ }).first();
  const original = await viewBox();
  const box = await label.boundingBox();
  await page.mouse.move(box.x + 1, box.y + box.height / 2);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width - 1, box.y + box.height / 2, { steps: 12 });
  await page.mouse.up();
  await expect.poll(() => label.evaluate(() => getSelection().toString())).toBe('Start');
  expect(await viewBox()).toBe(original);
  await page.keyboard.press('ControlOrMeta+C');
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe('Start');

  // A node shape is non-text, not just the empty outer canvas.
  const rect = frame.locator('g.node').filter({ hasText: /^Start$/ }).locator('rect').first();
  const r = await rect.boundingBox();
  await page.mouse.move(r.x + 3, r.y + 3);
  await page.mouse.down();
  await page.mouse.move(r.x + 103, r.y + 63, { steps: 10 });
  await page.mouse.up();
  await expect.poll(viewBox).not.toBe(original);
  const panned = await viewBox();
  await page.mouse.wheel(0, -100);
  await expect.poll(viewBox).not.toBe(panned);
  await label.click();
  await page.keyboard.press('Escape'); // Trusted child runtime forwards only close.
  await expect(dialog).not.toBeVisible();
});

test('mobile uses native pinch zoom, drag scrolling and selection without custom gesture interception', async ({ browser }) => {
  const context = await browser.newContext({ hasTouch: true, isMobile: true, viewport: { width: 390, height: 844 } });
  try {
    const page = await context.newPage();
    const { card } = await setup(page, 'chat');
    await page.setViewportSize({ width: 390, height: 844 });
    const preview = card.locator('figure iframe').first();
    await expect(preview).toHaveAttribute('data-ready', 'true');
    await preview.contentFrame().locator('text').filter({ hasText: /^Start$/ }).first().tap();
    const dialog = page.getByRole('dialog');
    await expect(dialog).toBeVisible();
    await expect(dialog.locator('iframe')).toHaveAttribute('data-ready', 'true');
    const frame = dialog.locator('iframe').contentFrame();
    const svg = frame.locator('body > svg');
    const initial = await svg.getAttribute('viewBox');
    const behavior = await svg.evaluate(svg => {
      const event = new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerType: 'touch', pointerId: 99 });
      svg.dispatchEvent(event);
      return { prevented: event.defaultPrevented, captured: svg.hasPointerCapture(99), action: getComputedStyle(svg).touchAction };
    });
    expect(behavior).toEqual({ prevented: false, captured: false, action: 'auto' });
    const cdp = await context.newCDPSession(page);
    // This headless Chromium ignores touch-source native compositor gestures
    // even on a plain page. Mouse-source pinch exercises browser page zoom;
    // touch non-interception is asserted above and in the pointer unit tests.
    await cdp.send('Input.synthesizePinchGesture', { x: 195, y: 420, scaleFactor: 2, gestureSourceType: 'mouse' });
    await expect.poll(() => page.evaluate(() => visualViewport.scale)).toBeGreaterThan(1.2);
    expect(await svg.getAttribute('viewBox')).toBe(initial); // Browser zoom, not custom diagram zoom.
    const before = await page.evaluate(() => ({ x: visualViewport.offsetLeft, y: visualViewport.offsetTop }));
    await cdp.send('Input.synthesizeScrollGesture', { x: 190, y: 420, xDistance: -60, yDistance: -70, gestureSourceType: 'mouse' });
    await expect.poll(() => page.evaluate(() => visualViewport.offsetLeft + visualViewport.offsetTop)).not.toBe(before.x + before.y);
    // Native text selection remains enabled; do not install a touch selection/copy implementation.
    const label = frame.locator('text').filter({ hasText: /^Start$/ }).first();
    expect(await label.evaluate(node => getComputedStyle(node).userSelect)).toBe('text');
    await cdp.send('Input.synthesizePinchGesture', { x: 50, y: 100, scaleFactor: .5, gestureSourceType: 'mouse' });
    await expect.poll(() => page.evaluate(() => visualViewport.scale)).toBeLessThan(1.1);
    await dialog.getByRole('button', { name: 'Close diagram' }).tap();
    await expect(dialog).not.toBeVisible();
  } finally { await context.close(); }
});

test('Raw/unmount removes display documents; unchanged messages keep existing documents', async ({ page }) => {
  const { card, publish } = await setup(page, 'chat');
  await expect(card.locator('figure iframe')).toHaveCount(2);
  await page.evaluate(() => {
    window.originalFrames = [...document.querySelectorAll('figure iframe')];
  });
  await page.locator('#chat-composer').fill('Keep previous diagrams mounted');
  publish({ id: id('c'), parentId: id('b'), role: 'user', agentId: 'assistant', timestamp: '2026-01-01T00:00:01Z', blobIds: [], content: 'Another message' });
  await expect(page.locator('.chat-main .message')).toHaveCount(3);
  expect(await page.evaluate(() => window.originalFrames.every(frame => frame.isConnected))).toBe(true);
  // Re-select the original assistant card after the append.
  const assistant = page.locator('.chat-main .message-assistant').first();
  const dialog = await openDiagram(page, assistant);
  await dialog.getByRole('button', { name: 'Close diagram' }).click();
  await assistant.getByRole('button', { name: 'Raw', exact: true }).click();
  await expect(assistant.locator('.message-raw')).toHaveText(source);
  await expect(assistant.locator('iframe, img')).toHaveCount(0);
  expect(await page.evaluate(() => window.originalFrames.every(frame => !frame.isConnected))).toBe(true);
  await assistant.getByRole('button', { name: 'Raw', exact: true }).click();
  await expect(assistant.locator('figure iframe')).toHaveCount(2);
  expect(await page.evaluate(() => window.diagramUrls)).toEqual([]);
});

test('node and link styles survive sandbox rendering and SVG sanitization', async ({ page }) => {
  const { card, publish, externalRequests } = await setup(page, 'chat');
  const content = fence(`flowchart LR
    A[User prompt] --> B[Tool call]
    B --> C[Missing result]
    A --> D[New continuation]

    style C fill:#b91c1c,color:#fff
    style D fill:#228B22,color:#fff
    linkStyle default stroke:#123456,stroke-width:3px
    linkStyle 1 stroke:#abcdef,opacity:0.6`);
  publish({ id: id('c'), parentId: id('b'), role: 'assistant', agentId: 'assistant',
    timestamp: '2026-01-01T00:00:01Z', blobIds: [], content });
  await expect(page.locator('.chat-main .message')).toHaveCount(3);
  const iframe = card.locator('figure iframe');
  await expect(iframe).toHaveAttribute('data-ready', 'true');
  const frame = iframe.contentFrame();
  const node = label => frame.locator('g.node').filter({ hasText: label }).locator('rect').first();
  await expect(node('Missing result')).toHaveCSS('fill', 'rgb(185, 28, 28)');
  await expect(node('continuation')).toHaveCSS('fill', 'rgb(34, 139, 34)');
  const edges = frame.locator('path.flowchart-link');
  await expect(edges.first()).toHaveCSS('stroke-width', '3px');
  const styledEdge = frame.locator('path.flowchart-link[id*="B_C"]');
  await expect(styledEdge).toHaveCSS('stroke', 'rgb(171, 205, 239)');
  await expect(styledEdge).toHaveCSS('opacity', '0.6');
  expect(externalRequests).toEqual([]);
});

test('original skills-refresh diagram keeps its colors/line breaks, without images or controls', async ({ page }) => {
  await setup(page, 'chat');
  const original = readFileSync(new URL('./fixtures/skills-refresh.mmd', import.meta.url), 'utf8');
  await page.evaluate(source => {
    const host = document.createElement('section'); host.id = 'skills-refresh-diagram'; document.body.append(host);
    host.append(window.yallmoMarkdown.render(source)); window.disposeRefreshDiagram = window.yallmoMarkdown.enhance(host);
  }, fence(original));
  const iframe = page.locator('#skills-refresh-diagram iframe');
  await expect(iframe).toHaveAttribute('data-ready', 'true');
  const frame = iframe.contentFrame();
  const svg = await frame.locator('svg').innerHTML();
  expect(svg).toContain('#fff3cd'); expect(svg).toContain('#dbeafe');
  const rows = await frame.locator('[id$="flowchart-View-1"] .text-outer-tspan').allTextContents();
  expect(rows[0]).toBe('SkillsView'); expect(rows.slice(1).join(' ')).toBe('Explicit refresh action and result');
  await expect(page.locator('#skills-refresh-diagram img, #skills-refresh-diagram button')).toHaveCount(0);
  await page.evaluate(() => { window.disposeRefreshDiagram(); document.querySelector('#skills-refresh-diagram').remove(); });
});

test('app CSP authorizes only build-owned scripts; no server HTML or image endpoint is requested', async ({ page }) => {
  const tags = await mermaidRendererPlugin().transformIndexHtml();
  const policy = `default-src 'none'; ${tags[0].attrs.content}; style-src 'self' 'unsafe-inline'; frame-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'`;
  const requests = [];
  page.on('request', request => requests.push(request.url()));
  await page.route('http://127.0.0.1:5188/', route => route.fulfill({ contentType: 'text/html', headers: { 'Content-Security-Policy': policy }, body: '<!doctype html><html lang="en"><head><link rel="stylesheet" href="/style.css"><script type="module" src="/markdown-bootstrap.js"></script></head><body><main></main></body></html>' }));
  await page.goto('/');
  await page.waitForFunction(() => !!window.yallmoMarkdown);
  await page.evaluate(source => {
    const host = document.querySelector('main'); host.append(window.yallmoMarkdown.render(source)); window.cancelDiagram = window.yallmoMarkdown.enhance(host);
  }, fence(flowchart));
  await expect(page.locator('figure iframe')).toHaveAttribute('data-ready', 'true');
  expect(requests.some(url => /mermaid-renderer-.*\.html|\.svg(?:$|\?)|^blob:|^data:/.test(url))).toBe(false);
  await expect(page.locator('img')).toHaveCount(0);
});

test('renderer and interactive display deny parent/storage access, injected scripts and network', async ({ page }) => {
  const dispatched = [];
  await page.route('https://tracker.test/**', route => { dispatched.push(route.request().url()); return route.abort(); });
  const { card } = await setup(page, 'chat');
  const dialog = await openDiagram(page, card);
  const frame = dialog.locator('iframe').contentFrame();
  const result = await frame.locator('body').evaluate(async () => {
    let parentDenied = false; try { parent.document.body; } catch { parentDenied = true; }
    let storageDenied = false; try { localStorage.getItem('test'); } catch { storageDenied = true; }
    window.injectedScriptRan = false;
    const script = document.createElement('script'); script.textContent = 'window.injectedScriptRan = true'; document.body.append(script);
    const image = document.createElement('img'); image.setAttribute('onerror', 'window.injectedScriptRan = true'); image.src = 'https://tracker.test/pixel'; document.body.append(image);
    const style = document.createElement('style'); style.textContent = '@import url(https://tracker.test/style.css); body { background:url(https://tracker.test/background) }'; document.head.append(style);
    let fetchDenied = false; try { await fetch('https://tracker.test/data'); } catch { fetchDenied = true; }
    return { parentDenied, storageDenied, fetchDenied, scriptRan: window.injectedScriptRan };
  });
  expect(result).toEqual({ parentDenied: true, storageDenied: true, fetchDenied: true, scriptRan: false });
  expect(dispatched).toEqual([]);
  const rejected = await page.evaluate(async () => {
    const { render } = await import('/mermaid-sandbox.js');
    const results = [];
    for (const source of ['flowchart LR\n A["<br onclick=alert(1)>x"]', 'flowchart LR\n A@{img: "https://tracker.test/pixel"}', 'flowchart LR\n A-->B\n classDef a fill:url(https://tracker.test/color)', '%%{init: {"securityLevel":"loose"}}%%\nflowchart LR\n A-->B']) {
      try { await render(window, source, {}, new AbortController().signal); results.push(false); } catch { results.push(true); }
    }
    return results;
  });
  expect(rejected).toEqual([true, true, true, true]);
  expect(dispatched).toEqual([]);
});


test('preview/fullscreen canvases are truly transparent and preserve diagram colors', async ({ page }) => {
  const { card } = await setup(page, 'chat');
  const preview = card.locator('figure iframe').first();
  await expect(preview).toHaveAttribute('data-ready', 'true');
  await card.locator('figure').first().evaluate(figure => { figure.style.background = '#345678'; });
  const assertTransparent = async (iframe, background) => {
    const frame = iframe.contentFrame();
    const colors = await frame.locator('body > svg').evaluate(svg => ({
      html: getComputedStyle(document.documentElement).backgroundColor,
      body: getComputedStyle(document.body).backgroundColor,
      svg: getComputedStyle(svg).backgroundColor,
      scheme: getComputedStyle(document.documentElement).colorScheme,
    }));
    expect(colors).toEqual({ html: 'rgba(0, 0, 0, 0)', body: 'rgba(0, 0, 0, 0)', svg: 'rgba(0, 0, 0, 0)', scheme: 'dark' });
    const bounds = await iframe.boundingBox();
    // Compare real browser pixels, not just computed transparent CSS: mismatched
    // iframe schemes can paint a white canvas despite transparent computed styles.
    const corner = await page.screenshot({ clip: { x: Math.ceil(bounds.x + 1), y: Math.ceil(bounds.y + 1), width: 1, height: 1 } });
    await page.evaluate(background => {
      const sample = document.createElement('div'); sample.id = 'background-sample';
      sample.style.cssText = `position:fixed;left:0;top:0;width:2px;height:2px;z-index:2147483647;background:${background};`;
      const parent = document.querySelector('dialog[open]') || document.body;
      parent.append(sample);
    }, background);
    const sample = await page.screenshot({ clip: { x: 0, y: 0, width: 1, height: 1 } });
    expect(corner.equals(sample)).toBe(true);
    await page.locator('#background-sample').evaluate(node => node.remove());
  };
  await assertTransparent(preview, '#345678');
  const dialog = await openDiagram(page, card);
  await dialog.evaluate(dialog => { dialog.style.background = '#563478'; });
  const fullscreen = dialog.locator('iframe');
  // Even a renderer-supplied root background must not paint the display canvas.
  await fullscreen.contentFrame().locator('svg').evaluate(svg => { svg.style.background = 'white'; });
  await assertTransparent(fullscreen, '#563478');
  const nodeFill = await fullscreen.contentFrame().locator('g.node rect').first().evaluate(rect => getComputedStyle(rect).fill);
  expect(nodeFill).not.toBe('rgba(0, 0, 0, 0)');
  await dialog.getByRole('button', { name: 'Close diagram' }).click();
});
