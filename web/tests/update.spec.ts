import { expect, type Browser } from "@playwright/test";
import app from "../package.json" with { type: "json" };
import { test, type Server } from "./server";

/** The desktop app's page with a stand-in for its native part, which has found version 0.9.0. */
async function open(browser: Browser, server: Server, { allowed = true, fails = false } = {}) {
  const page = await browser.newPage();
  await page.addInitScript(({ allowed, fails }) => {
    const w = window as any;
    w.calls = [];
    const invoke = async (command: string, args?: any) => {
      if (/update/.test(command)) w.calls.push(command);
      const on = localStorage.getItem("native") !== "off"; // stands for the file that the app keeps
      if (command === "updates") return allowed ? on : null;
      if (command === "set_updates") return localStorage.setItem("native", args.on ? "on" : "off");
      if (command === "check_update") return allowed && on ? "0.9.0" : null;
      if (command === "install_update") return new Promise((done, failed) => setTimeout(fails ? failed : done, 500));
      return null;
    };
    w.__TAURI__ = { core: { invoke }, event: { listen: async () => {} } };
  }, { allowed, fails });
  await page.goto(server.url);
  await page.getByRole("button", { name: "Use without an account" }).click();
  await page.getByLabel("Note", { exact: true }).waitFor();
  const calls = () => page.evaluate(() => (window as any).calls as string[]);
  const count = async (command: string) => (await calls()).filter((c) => c === command).length;
  return { page, count, button: page.getByRole("button", { name: /^Updat/ }), row: page.getByRole("switch", { name: "Check for updates" }) };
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
  await expect(button).toHaveCount(1);
});

test("with NOTEHEIM_UPDATES=off the switch can't be used", async ({ server, browser }) => {
  const { page, button, row } = await open(browser, server, { allowed: false });
  await page.getByRole("button", { name: "Settings" }).click();
  await expect(row).not.toBeChecked();
  await expect(row).toBeDisabled();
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
});
