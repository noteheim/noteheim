import { expect, type Browser } from "@playwright/test";
import app from "../package.json" with { type: "json" };
import { test, type Server } from "./server";

/** The desktop app's page with a stand-in for its native part, which has found version 0.9.0. */
async function open(browser: Browser, server: Server, { allowed = true, fails = false, version = "0.9.0", install = true, offline = false } = {}) {
  const page = await browser.newPage();
  await page.addInitScript(({ allowed, fails, version, install, offline }) => {
    const w = window as any;
    w.calls = [];
    const invoke = async (command: string, args?: any) => {
      if (/update/.test(command)) w.calls.push(command);
      const on = localStorage.getItem("native") !== "off"; // stands for the file that the app keeps
      if (command === "updates") return allowed ? on : null;
      if (command === "set_updates") return localStorage.setItem("native", args.on ? "on" : "off");
      if (command === "check_update") {
        if (offline) throw "There is no connection";
        return version && allowed && (on || args.byHand) ? { version, install } : null;
      }
      if (command === "install_update") return new Promise((done, failed) => setTimeout(fails ? failed : done, 500));
      return null;
    };
    w.__TAURI__ = { core: { invoke }, event: { listen: async () => {} } };
  }, { allowed, fails, version, install, offline });
  await page.goto(server.url);
  await page.getByRole("button", { name: "Use without an account" }).click();
  await page.getByLabel("Note", { exact: true }).waitFor();
  const calls = () => page.evaluate(() => (window as any).calls as string[]);
  const count = async (command: string) => (await calls()).filter((c) => c === command).length;
  return { page, count, button: page.getByRole("button", { name: /^Updat/ }), row: page.getByRole("switch", { name: "Check for updates automatically" }), check: page.getByRole("button", { name: "Check now" }), said: page.getByRole("status").filter({ hasText: "Updates" }) };
}

test("the desktop app is updated with a button", async ({ server, browser }) => {
  const { page, count, button } = await open(browser, server);
  await expect(button).toHaveText("Update");
  await button.click();
  await expect(button).toHaveText("Updating…");
  await expect(button).toBeDisabled();
  expect(await count("install_update")).toBe(1);
  await page.close();

  const failing = await open(browser, server, { fails: true });
  await failing.button.click();
  await expect(failing.page.getByText("The update couldn't be installed")).toBeVisible();
  await expect(failing.button).toHaveText("Update");
});

test("update checks can be turned off in the desktop app", async ({ server, browser }) => {
  const { page, button, row } = await open(browser, server);
  await expect(button).toBeVisible();
  await page.getByRole("button", { name: "Settings" }).click();
  await expect(row).toBeChecked();
  await row.click();
  await expect(row).not.toBeChecked();
  await expect(button).toHaveCount(0);
  await page.reload();
  await page.getByLabel("Note", { exact: true }).waitFor();
  await page.getByRole("button", { name: "Settings" }).click();
  await expect(row).not.toBeChecked();
  await expect(button).toHaveCount(0);
  await row.click();
  await expect(button).toHaveCount(2); // above the notes, and in Settings
});

test("Settings of the desktop app check for updates by hand", async ({ server, browser }) => {
  const settings = async (options: object) => {
    const app = await open(browser, server, options);
    await app.page.getByRole("button", { name: "Settings" }).click();
    return app;
  };
  const newest = await settings({ version: "" });
  await expect(newest.said).toContainText(`You have version ${app.version}`);
  await newest.check.click();
  await expect(newest.said).toContainText("Checking…");
  await expect(newest.check).toBeDisabled();
  await expect(newest.said).toContainText(`You have the newest version, ${app.version}`);
  await expect(newest.check).toBeEnabled();
  await newest.page.close();

  const offline = await settings({ offline: true });
  await offline.check.click();
  await expect(offline.said).toContainText("The check didn't work");
  await offline.page.close();

  const flatpak = await settings({ install: false });
  await flatpak.check.click();
  await expect(flatpak.said).toContainText("Noteheim 0.9.0 is here. Flatpak installs it");
  await expect(flatpak.button).toHaveCount(0);
  await flatpak.page.close();

  // Also when it doesn't check by itself.
  const { page, said, row, check, count } = await settings({});
  const inSettings = page.getByRole("dialog").getByRole("button", { name: /^Updat/ });
  await expect(said).toContainText("Noteheim 0.9.0 is here");
  await row.click();
  await expect(said).toContainText(`You have version ${app.version}`);
  await check.click();
  await expect(said).toContainText("Noteheim 0.9.0 is here");
  await inSettings.click();
  await expect(inSettings).toHaveText("Updating…");
  expect(await count("install_update")).toBe(1);
});

test("with NOTEHEIM_UPDATES=off nothing can be checked", async ({ server, browser }) => {
  const { page, button, row, check } = await open(browser, server, { allowed: false });
  await page.getByRole("button", { name: "Settings" }).click();
  await expect(row).not.toBeChecked();
  await expect(row).toBeDisabled();
  await expect(check).toHaveCount(0);
  await expect(button).toHaveCount(0);
});

test("Settings say what the app is @phone", async ({ server, browser }) => {
  const page = await server.device(browser);
  await page.getByRole("button", { name: "Settings" }).click();
  await page.getByRole("button", { name: "About" }).click();
  await expect(page.getByRole("dialog", { name: "About" })).toContainText(`Version ${app.version}`);
  await expect(page.getByRole("link", { name: "License" })).toHaveAttribute("href", /LICENSE$/);
  await page.getByRole("button", { name: "Back" }).click();
  await expect(page.getByRole("dialog", { name: "Settings" })).toBeVisible();
});

test("a browser has nothing to update", async ({ server, browser }) => {
  const page = await server.device(browser);
  await page.getByRole("button", { name: "Settings" }).click();
  await page.getByRole("button", { name: "Sign out", exact: true }).waitFor();
  await expect(page.getByRole("switch", { name: "Check for updates" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Check now" })).toHaveCount(0);
});
