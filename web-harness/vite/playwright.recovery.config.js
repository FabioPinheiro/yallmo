import { defineConfig } from '@playwright/test';
import os from 'node:os';
import path from 'node:path';

// Entirely synthetic auth/RPC: no configured provider, user conversation or live server is accessed.
process.env.PLAYWRIGHT_NO_COPY_PROMPT = '1';
export default defineConfig({
  testDir: './e2e', testMatch: ['wasm-apps.spec.js', 'file-edited.spec.js', 'tool-recovery.spec.js', 'agents-inspection.spec.js', 'compact-view.spec.js', 'disconnect-recovery.spec.js', 'session-activity.spec.js', 'subscription-lifecycle.spec.js', 'graph-sidebar.spec.js', 'graph-layout.spec.js', 'graph-explorer.spec.js', 'mobile-navigation.spec.js', 'mobile-toolbar.spec.js', 'settings-drawer.spec.js', 'debug-inference.spec.js', 'usage-footer.spec.js', 'message-raw.spec.js', 'mermaid.spec.js', 'server-restart.spec.js'], workers: 1, retries: 0,
  timeout: 30000, reporter: [['line']],
  outputDir: path.join(os.tmpdir(), 'yallmo-recovery-playwright'),
  webServer: {
    command: 'npm run dev -- --host 127.0.0.1 --port 5188',
    url: 'http://127.0.0.1:5188', reuseExistingServer: false,
  },
  use: {
    baseURL: 'http://127.0.0.1:5188', browserName: 'chromium', headless: true,
    trace: 'off', video: 'off', screenshot: 'off',
    launchOptions: process.env.YALLMO_TEST_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.YALLMO_TEST_CHROMIUM_EXECUTABLE } : undefined,
  },
});
