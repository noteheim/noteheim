import { defineConfig, devices } from "@playwright/test";

// Browsers don't find the speakers, otherwise the memos and songs of the tests beep. In CI there are none either.
const env = { ...process.env, PULSE_SERVER: "none", PIPEWIRE_REMOTE: "none" } as Record<string, string>;

export default defineConfig({
  testDir: "tests",
  fullyParallel: true,
  workers: process.env.CI ? 2 : 4,
  timeout: process.env.CLOUD ? 60_000 : 20_000, // some write hundreds of notes first, which is slower there
  retries: process.env.CI ? 1 : 0,
  reporter: "list",
  use: { launchOptions: { env } },
  projects: [
    { name: "chromium", use: { ...devices["Desktop Chrome"], launchOptions: { env, args: ["--disable-audio-output"] } } },
    { name: "webkit", use: { ...devices["Desktop Safari"] } },
    { name: "iphone", use: { ...devices["iPhone 15"] }, grep: /@phone/ },
  ],
});
