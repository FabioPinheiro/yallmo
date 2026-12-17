import { defineConfig } from '@playwright/test';
import recovery from './playwright.recovery.config.js';

// A fresh Vite build is a prerequisite, even when invoking this config directly.
// This bundles the already-linked Scala.js output, just like npm run build.
export default defineConfig({
  ...recovery,
  testMatch: ['mermaid.spec.js', 'mermaid-production.spec.js'],
  webServer: {
    ...recovery.webServer,
    command: `npm run build && ${recovery.webServer.command}`,
    timeout: 120000,
  },
});
