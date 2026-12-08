import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "./e2e",
  outputDir: "../target/playwright-results",
  use: {
    baseURL: "http://127.0.0.1:5189",
    browserName: "chromium",
    launchOptions: process.env.FABIOPINHEIRO_TEST_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.FABIOPINHEIRO_TEST_CHROMIUM_EXECUTABLE }
      : undefined,
  },
  projects: [
    { name: "desktop", use: { viewport: { width: 1280, height: 800 } } },
    { name: "mobile", use: { viewport: { width: 375, height: 812 } } },
  ],
  webServer: {
    command: "npm run dev -- --host 127.0.0.1 --port 5189",
    url: "http://127.0.0.1:5189",
    reuseExistingServer: false,
  },
});
