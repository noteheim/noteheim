import { expect, type Browser, type Page } from "@playwright/test";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { CLOUD, test, type Server } from "./server";

const HOUR = 3600_000;
const bell = (p: Page) => p.getByTitle("Reminder", { exact: true });
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
const rung = (p: Page) => p.getByText("Reminder: ", { exact: false });
async function write(p: Page, text: string) {
  await p.getByLabel("Note", { exact: true }).fill(text);
  await p.getByRole("button", { name: "Save", exact: true }).click();
  await expect(saved(p).last()).toBeVisible();
}
async function menu(p: Page, item: string) {
  await p.locator("article").last().getByRole("button", { name: "Message options" }).click();
  await p.getByRole("menuitem", { name: item }).click();
}
/** The field takes local time, in whole minutes. */
const local = (p: Page, t: number) => p.evaluate((t) => new Date(t - new Date(t).getTimezoneOffset() * 60_000).toISOString().slice(0, 16), t);
async function remind(p: Page, at: number, item = "Remind me") {
  await menu(p, item);
  await p.getByRole("dialog").getByLabel("Remind me").fill(await local(p, at));
  await p.getByRole("dialog").getByRole("button", { name: "Save" }).click();
  await expect(p.getByRole("dialog")).toHaveCount(0); // it fades, with a Save button in it
}

test("the server hears when a reminder changes, to tell closed phones", async ({ server, browser }) => {
  const page = await server.device(browser);
  const wakes: unknown[] = [];
  page.on("request", (r) => {
    if (r.method() === "PATCH") wakes.push(r.postDataJSON().wake);
    if (r.method() === "DELETE") wakes.push(new URL(r.url()).search);
  });
  const edit = async (text: string) => {
    await menu(page, "Edit");
    await page.getByLabel("Note", { exact: true }).fill(text);
    await page.keyboard.press("Enter");
  };
  await write(page, "milk");
  await edit("oat milk");
  await expect.poll(() => wakes).toEqual([false]);
  await remind(page, Date.now() + HOUR);
  await expect.poll(() => wakes).toEqual([false, true]);
  await expect(bell(page)).toHaveCount(1);
  await edit("oat milk, eggs"); // a closed phone should say this
  await expect.poll(() => wakes).toEqual([false, true, true]);
  await expect(saved(page)).toHaveCount(1);
  await menu(page, "Delete");
  await page.getByRole("alertdialog").getByRole("button", { name: "Delete" }).click();
  await expect.poll(() => wakes).toEqual([false, true, true, "?wake=1"]);
});

test("a reminder set on one device rings on the other one", async ({ server, browser }) => {
  const [pc, phone] = [await server.device(browser), await (await browser.newContext()).newPage()];
  await phone.clock.install();
  await phone.goto(server.url);
  await server.signIn(phone);
  await write(pc, "milk");
  await expect(phone.locator("article")).toHaveCount(1);
  await phone.clock.runFor(6000); // from here on, it knows since when it is signed in

  await remind(pc, Date.now() + HOUR);
  for (const p of [pc, phone]) await expect(bell(p)).toHaveCount(1);
  await expect(pc.getByText("edited")).toHaveCount(0);

  // Changed on both at the same time, one of them offline: the text and the reminder both stay.
  await phone.context().setOffline(true);
  await menu(phone, "Edit");
  await phone.getByLabel("Note", { exact: true }).fill("oat milk");
  await phone.keyboard.press("Enter");
  await remind(pc, Date.now() + 3 * HOUR, "Change reminder");
  await expect(saved(pc)).toHaveCount(1);
  const time = await bell(pc).textContent();
  await phone.context().setOffline(false);
  for (const p of [pc, phone]) {
    await expect(p.locator("article")).toContainText("oat milk");
    await expect(p.getByText("edited")).toHaveCount(1);
    await expect(bell(p)).toHaveText(time!);
  }

  await phone.clock.fastForward(2 * HOUR);
  await expect(rung(phone)).toHaveCount(0);
  await phone.clock.fastForward(1.1 * HOUR);
  await phone.clock.runFor(6000);
  await expect(rung(phone)).toHaveText("Reminder: oat milk");
  // Only once, also after it's opened again.
  await phone.reload();
  await expect(bell(phone)).toHaveCount(1);
  await phone.clock.runFor(12_000);
  await expect(rung(phone)).toHaveCount(0);

  await menu(pc, "Change reminder");
  await pc.getByRole("button", { name: "Remove" }).click();
  for (const p of [pc, phone]) await expect(bell(p)).toHaveCount(0);
});

test("a reminder in another year says which", async ({ server, browser }) => {
  const page = await server.device(browser);
  await write(page, "passport");
  const year = new Date().getFullYear();
  await remind(page, new Date(year + 2, 5, 1, 12).getTime());
  await expect(page.locator(".reminder")).toContainText(`${year + 2}`);
  // The end of this year, unless that is over by now.
  await remind(page, new Date(year, 11, 31, 23, 59).getTime(), "Change reminder");
  await expect(page.locator(".reminder")).not.toContainText(`${year}`);
});

test("a reminder missed while the app was closed rings when it's opened, also without a connection", async ({ server, browser }) => {
  const page = await (await browser.newContext()).newPage();
  await page.clock.install();
  await page.goto(server.url);
  await server.signIn(page);
  await write(page, "call home");
  await page.clock.runFor(6000);
  await server.stop();
  await remind(page, Date.now() + HOUR);
  await expect(bell(page)).toHaveCount(1);
  await page.waitForTimeout(300);
  await server.start(); // the page has to come from somewhere
  await page.route("**/api/**", (r) => r.abort());
  await page.goto("about:blank");
  await page.clock.fastForward(2 * HOUR);
  await page.goto(server.url);
  await page.clock.runFor(6000);
  await expect(rung(page)).toHaveText("Reminder: call home");
});

/** Signed in, and its clock can be moved. */
async function clocked(server: Server, browser: Browser, options = {}) {
  const page = await (await browser.newContext(options)).newPage();
  await page.clock.install();
  await page.goto(server.url);
  await server.signIn(page);
  await page.getByLabel("Note", { exact: true }).waitFor();
  return page;
}

test("a reminder set without a connection rings before there is one", async ({ server, browser }) => {
  const page = await clocked(server, browser);
  await write(page, "take the pills");
  await page.clock.runFor(6000);
  await page.context().setOffline(true);
  await remind(page, Date.now() + HOUR);
  await expect(bell(page)).toHaveCount(1);
  await page.clock.fastForward(1.1 * HOUR);
  await page.clock.runFor(6000);
  await expect(rung(page)).toHaveText("Reminder: take the pills");
  await page.clock.runFor(61_000);
  await expect(rung(page)).toHaveCount(0);
  // Not again when the server hears about it.
  await page.context().setOffline(false);
  await expect(saved(page)).toHaveCount(1);
  await page.clock.runFor(6000);
  await expect(rung(page)).toHaveCount(0);
});

test("reminders for the same time are all seen, whatever else is said", async ({ server, browser, browserName }) => {
  const page = await clocked(server, browser, browserName === "chromium" ? { permissions: ["clipboard-read", "clipboard-write"] } : {});
  await page.clock.runFor(6000);
  const at = Date.now() + HOUR;
  for (const [i, text] of ["take the pills", "call the doctor"].entries()) {
    await write(page, text);
    await remind(page, at);
    await expect(bell(page)).toHaveCount(i + 1);
  }
  await expect(saved(page)).toHaveCount(2);
  await page.clock.fastForward(1.1 * HOUR);
  await page.clock.runFor(6000);
  const both = ["Reminder: take the pills", "Reminder: call the doctor"];
  await expect(rung(page)).toHaveText(both);
  await menu(page, "Copy text");
  await expect(page.getByText("Copied")).toBeVisible();
  await page.clock.runFor(5000);
  await expect(page.getByText("Copied")).toHaveCount(0);
  await expect(rung(page)).toHaveText(both);
});

test("the server wakes up a closed browser once that is turned on", async ({ server, browser, browserName }) => {
  test.skip(browserName !== "chromium", "only Chromium lets a test deliver a push");
  test.skip(!!CLOUD, "the cloud sends only to the browsers' own services");
  const pushes: Buffer[] = [];
  const service = createServer((req, res) => {
    const parts: Buffer[] = [];
    req.on("data", (d) => parts.push(d)).on("end", () => (pushes.push(Buffer.concat(parts)), res.writeHead(201).end()));
  });
  await new Promise<void>((r) => service.listen(0, "127.0.0.1", r));
  const endpoint = `http://127.0.0.1:${(service.address() as AddressInfo).port}/push`;

  const context = await browser.newContext({ permissions: ["notifications"] });
  // The test browser has no push service of its own.
  await context.addInitScript((endpoint) => {
    let sub: any = null;
    const b64 = (n: number, first: number) => btoa(String.fromCharCode(first, ...Array(n - 1).fill(9))).replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");
    // A point on the curve: the generator of P-256.
    const p256dh = "BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU";
    const fake = PushManager.prototype as any;
    fake.getSubscription = async () => sub;
    fake.subscribe = async () => (sub = { options: {}, unsubscribe: async () => ((sub = null), true), toJSON: () => ({ endpoint, keys: { p256dh, auth: b64(16, 9) } }) });
  }, endpoint);
  const page = await context.newPage();
  /** What the server says to all devices. */
  let on: boolean | undefined;
  page.on("websocket", (ws) => ws.on("framereceived", ({ payload }) => void (on = payload === "pong" ? on : (JSON.parse(String(payload)).push ?? on))));
  await page.goto(server.url);
  await server.signIn(page);
  await write(page, "Žltý kôň");

  await page.getByRole("button", { name: "Settings" }).click();
  const toggle = page.getByRole("switch", { name: "Reminders when Noteheim is closed" });
  await expect(toggle).not.toBeChecked();
  await toggle.click();
  await expect(page.getByRole("alertdialog")).toContainText("their times will no longer be encrypted. What the notes say stays encrypted.");
  await page.getByRole("button", { name: "Cancel" }).click();
  await expect(toggle).not.toBeChecked();
  expect(on).toBe(false);
  await toggle.click();
  await page.getByRole("button", { name: "Turn on" }).click();
  await expect(toggle).toBeChecked();
  await expect.poll(() => on).toBe(true);
  await page.getByRole("button", { name: "Close" }).click();

  // Set on another device, for the minute that has just begun. That is due at once.
  const pc = await server.device(browser);
  await expect(bell(pc)).toHaveCount(0);
  await menu(pc, "Remind me");
  await pc.getByRole("dialog").getByLabel("Remind me").evaluate((e: HTMLInputElement) => e.removeAttribute("min"));
  await pc.getByRole("dialog").getByLabel("Remind me").fill(await local(pc, Date.now() - 60_000));
  await pc.getByRole("dialog").getByRole("button", { name: "Save" }).click();
  await expect.poll(() => pushes.length).toBe(1);
  expect(server.disk().includes("Žltý")).toBe(false);

  // The browser takes off its own layer of encryption, and hands the rest to the service worker.
  const { id, data } = await page.evaluate(async () => (await (await fetch("/api/messages")).json()).messages[0]);
  const cdp = await context.newCDPSession(page);
  const registration = new Promise<string>((r) => cdp.on("ServiceWorker.workerRegistrationUpdated", (e) => e.registrations[0] && r(e.registrations[0].registrationId)));
  await cdp.send("ServiceWorker.enable");
  // A browser without a window never shows notifications, so they are written down instead.
  const worker = context.serviceWorkers()[0];
  await worker.evaluate(() => {
    const w = self as any;
    w.shown = [];
    w.registration.showNotification = async (title: string, o: NotificationOptions) => w.shown.push([title, o.body, o.tag]);
  });
  const shown = () => worker.evaluate(() => (self as any).shown);
  const push = async (content: object) => cdp.send("ServiceWorker.deliverPushMessage", { origin: server.url, registrationId: await registration, data: JSON.stringify(content) });
  await push({ id, data });
  await expect.poll(shown).toEqual([["Reminder", "Žltý kôň", id]]);
  await push({ id: "unknown" });
  await expect.poll(shown).toContainEqual(["Reminder", "Open Noteheim to see the note", "unknown"]);

  // What a pressed notification opens.
  await page.goto(`${server.url}/?note=${id}`);
  await expect(page.locator("article.flash")).toContainText("Žltý kôň");
  expect(page.url()).toBe(`${server.url}/`);
  service.close();
});
