import { defineConfig } from '@playwright/test';
import os from 'node:os';
import path from 'node:path';

// Pinned Playwright otherwise writes a DOM "error-context.md" even with trace/screenshots off.
// Do not retain transcripts or authentication material in failure artifacts.
process.env.PLAYWRIGHT_NO_COPY_PROMPT = '1';

// Explicit opt-in; no server/model/container is started or replaced by this harness.
export default defineConfig({
  testDir: './e2e', testMatch: 'live-audio.spec.js', workers: 1, retries: 0,
  timeout: 120000, reporter: [['line']],
  outputDir: path.join(os.tmpdir(), 'yallmo-live-playwright'),
  use: {
    browserName: 'chromium', headless: true, trace: 'off', video: 'off', screenshot: 'off',
    launchOptions: process.env.YALLMO_LIVE_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.YALLMO_LIVE_CHROMIUM_EXECUTABLE } : undefined
  }
});
