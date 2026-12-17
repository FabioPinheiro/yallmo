import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { setup, openDiagram } from './fixtures/mermaid-harness.js';

// The dedicated config builds dist before starting the test server.
test('production bundle uses its packaged CSP hashes without diagram endpoints', async ({ page }) => {
  const root = new URL('../dist/', import.meta.url);
  const index = readFileSync(new URL('index.html', root), 'utf8');
  const hashes = readFileSync(new URL('diagram-script-hashes.txt', root), 'utf8').trim().split('\n');
  const policy = `default-src 'none'; script-src 'self' ${hashes.map(hash => `'${hash}'`).join(' ')}; style-src 'self' 'unsafe-inline'; frame-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'`;
  await page.route('http://127.0.0.1:5188/', route => route.fulfill({ contentType: 'text/html', headers: { 'Content-Security-Policy': policy }, body: index }));
  await page.route('**/assets/**', route => {
    const path = new URL(route.request().url()).pathname.slice(1);
    if (!/^assets\/[A-Za-z0-9._-]+$/.test(path)) return route.abort();
    const body = readFileSync(new URL(path, root));
    return route.fulfill({ contentType: path.endsWith('.css') ? 'text/css' : 'text/javascript', body });
  });
  const { card } = await setup(page, 'chat');
  const dialog = await openDiagram(page, card);
  await expect(dialog.getByRole('button')).toHaveCount(1);
  await expect(dialog.locator('img')).toHaveCount(0);
  await dialog.getByRole('button', { name: 'Close diagram' }).click();
});


