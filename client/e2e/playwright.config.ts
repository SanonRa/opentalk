import { defineConfig, devices } from '@playwright/test';

export default defineConfig({
  testDir: './tests',
  timeout: 30000,
  expect: { timeout: 5000 },
  fullyParallel: true,
  outputDir: '../../artifacts/hackathon-browser-speech/playwright-results-final-2',
  use: {
    baseURL: process.env.OPENTALK_URL ?? 'http://127.0.0.1:4174',
    headless: true,
    viewport: { width: 1280, height: 720 },
    ignoreHTTPSErrors: true,
  },
  ...(process.env.OPENTALK_URL
    ? {}
    : {
        webServer: {
          command: 'npm run dev -- --host 127.0.0.1 --port 4174',
          url: 'http://127.0.0.1:4174/opentalk/',
          reuseExistingServer: !process.env.CI,
          timeout: 30_000,
        },
      }),
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
});
