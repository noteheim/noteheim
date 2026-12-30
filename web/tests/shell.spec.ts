import { expect, type Browser } from "@playwright/test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { test, type Server } from "./server";

const systems = { linux: "X11; Linux x86_64", macos: "Macintosh; Intel Mac OS X 10_15_7", windows: "Windows NT 10.0; Win64; x64" };

/** The desktop app's page with a stand-in for its native part, signed in. */
async function desktop(server: Server, browser: Browser, ua: string, options = {}) {
  const page = await (await browser.newContext({ ...options, userAgent: `Mozilla/5.0 (${ua}) AppleWebKit/605.1.15 (KHTML, like Gecko)` })).newPage();
  await page.addInitScript(() => {
    const w = window as any;
    w.header = null;
    w.listeners = {};
    w.__TAURI__ = {
      core: { invoke: async (command: string, args: object) => (command === "header" && (w.header = args), command === "fullscreen" && (w.full = args), null) },
      event: { listen: async (name: string, f: Function) => ((w.listeners[name] = f), () => {}) },
    };
  });
  await page.goto(server.url);
  await server.connect(page);
  await server.signIn(page);
  await page.getByLabel("Note", { exact: true }).waitFor();
  return page;
}

for (const [system, ua] of Object.entries(systems))
  test(`the desktop app on ${system} has the right header bar`, async ({ server, browser }) => {
    const page = await desktop(server, browser, ua);
    await expect(page.locator("html")).toHaveClass({ linux: /\blinux\b/, macos: /\bmacos\b/, windows: /\bwindows\b/ }[system]!);
    const logo = page.locator("header h1 img");
    if (system === "macos") return void (await expect(logo).toBeVisible());
    if (system === "windows") {
      await expect(logo).toBeVisible();
      // The window buttons are in it, in the corner.
      const box = async (name: string) => (await page.locator(`[aria-label="${name}"]`).first().boundingBox())!;
      const [settings, minimize, close] = [await box("Settings"), await box("Minimize"), await box("Close window")];
      expect(settings.x + settings.width).toBeLessThanOrEqual(minimize.x);
      expect([close.x + close.width, close.y]).toEqual([page.viewportSize()!.width, 0]);
      // A checklist fills a narrow window, but not that corner.
      await page.setViewportSize({ width: 480, height: 700 });
      await page.locator("footer button").first().click();
      await page.getByRole("menuitem", { name: "Checklist" }).click();
      expect((await page.getByRole("button", { name: "Done" }).boundingBox())!.y).toBeGreaterThanOrEqual(close.height);
      await page.keyboard.press("Escape");
      // The webview's own menu has Refresh and Print in it.
      const menu = (selector: string) => page.locator(selector).evaluate((e) => e.dispatchEvent(new MouseEvent("contextmenu", { bubbles: true, cancelable: true })));
      expect(await menu("#app > header")).toBe(false);
      expect(await menu("footer textarea")).toBe(true);
      await page.getByRole("button", { name: "Emoji" }).click();
      await expect(page.locator("emoji-picker")).toBeVisible();
      await page.keyboard.press("Escape");
      await expect(page.locator("emoji-picker")).toHaveCount(0);
      return;
    }
    // It's a part of the window there, which tells the page what was chosen in it.
    await expect(page.locator("#app > header")).toHaveCount(0);
    await expect.poll(() => page.evaluate(() => (window as any).header)).toMatchObject({ chat: true, status: "" });
    const choose = (what: string) => page.evaluate((payload) => (window as any).listeners.header({ payload }), what);
    await choose("search");
    await expect(page.getByPlaceholder("Search messages and files")).toBeFocused();
    await page.getByRole("button", { name: "Close search" }).click();
    await choose("settings");
    await expect(page.getByRole("dialog", { name: "Settings" })).toBeVisible();
  });

test("a photo in the desktop app covers the whole screen, and the chat stays as it was", async ({ server, browser }) => {
  const page = await desktop(server, browser, systems.linux, { viewport: { width: 480, height: 600 } });
  const full = () => page.evaluate(() => (window as any).full);
  const chat = page.locator("#app");
  const sample = readFileSync(join(import.meta.dirname, "../public/icon-512.png"));
  await page.locator("input[type=file]").first().setInputFiles({ name: "a.png", mimeType: "image/png", buffer: sample });
  await page.getByRole("button", { name: "Save", exact: true }).click();
  await page.getByRole("button", { name: /^Open / }).click();
  await expect.poll(full).toEqual({ on: true });
  await page.setViewportSize({ width: 1280, height: 800 });
  expect(await page.getByRole("dialog").boundingBox()).toEqual({ x: 0, y: 0, width: 1280, height: 800 });
  expect(await chat.evaluate((e: HTMLElement) => [e.offsetWidth, e.offsetHeight])).toEqual([480, 600]);
  await page.keyboard.press("Escape");
  await expect.poll(full).toEqual({ on: false });
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect.poll(() => chat.evaluate((e: HTMLElement) => [e.offsetWidth, e.offsetHeight])).toEqual([1280, 800]);
});

test("a big photo in the app for macOS is shown as large as the screen, and whole when it's zoomed", async ({ server, browser }) => {
  const page = await desktop(server, browser, systems.macos, { viewport: { width: 800, height: 600 }, screen: { width: 800, height: 600 }, deviceScaleFactor: 1 });
  await page.evaluate(async () => {
    const c = Object.assign(document.createElement("canvas"), { width: 3000, height: 4000 });
    c.getContext("2d")!.fillRect(0, 0, 3000, 2000);
    const { toBlob } = HTMLCanvasElement.prototype;
    const photo = await new Promise<Blob>((r) => toBlob.call(c, (b) => r(b!), "image/jpeg"));
    // Nothing gets smaller, so the original is sent.
    HTMLCanvasElement.prototype.toBlob = function (done, type, quality) {
      if (this.height > 1000) done(new Blob([new Uint8Array(photo.size + 1)], { type }));
      else toBlob.call(this, done, type, quality);
    };
    const files = new DataTransfer();
    files.items.add(new File([photo], "big.jpg", { type: "image/jpeg" }));
    const input = document.querySelector<HTMLInputElement>("input[type=file]")!;
    input.files = files.files;
    input.dispatchEvent(new Event("change", { bubbles: true }));
  });
  await page.getByRole("button", { name: "Save", exact: true }).click();
  await page.getByRole("button", { name: "Open big.jpg" }).click();
  const photo = page.getByRole("dialog").locator('img[src^="blob:"]');
  const size = () => photo.evaluate((i: HTMLImageElement) => [i.naturalWidth, i.naturalHeight]);
  await expect.poll(size).toEqual([450, 600]);
  await photo.dblclick();
  await expect.poll(size).toEqual([3000, 4000]);
  await expect(page.locator(".stage.zoomed")).toHaveCount(1);
});

for (const system of ["linux", "macos", "windows"] as const)
  test(`plans on ${system} don't cover the window buttons`, async ({ server, browser }) => {
    const page = await desktop(server, browser, systems[system], { viewport: { width: 480, height: 400 } });
    await page.context().route("**/api/me", async (r) => r.fulfill({ json: { ...(await (await r.fetch()).json()), plan: "free" } }));
    await page.routeWebSocket("**/api/events?*", (ws) => {
      const real = ws.connectToServer();
      real.onMessage((m) => ws.send(`${m}`.replace('"me":{', '"me":{"plan":"free",')));
    });
    const plan = (id: string) => ({ id, name: id, price: "€10 a year", space: "20 GB", note: "", button: `Get ${id}` });
    const plans = { plans: ["free", "plus", "power"].map(plan), rows: [{ name: "Space", values: ["1 GB", "20 GB", "200 GB"] }], notes: [], small: "", links: "Links are a Plus feature." };
    await page.context().route("**/plans.json", (r) => r.fulfill({ json: plans }));
    await page.reload();
    await page.locator("input[type=file]").first().setInputFiles({ name: "a.txt", mimeType: "text/plain", buffer: Buffer.from("a") });
    await page.getByRole("button", { name: "Save", exact: true }).click();
    await page.locator("[data-file]", { hasText: "a.txt" }).dispatchEvent("contextmenu", { clientX: 50, clientY: 50, bubbles: true });
    await page.getByRole("menuitem", { name: "Public link" }).click();
    await expect(page.getByRole("heading", { name: /^plus/ })).toBeVisible();

    const dialog = (await page.getByRole("dialog", { name: "Plans" }).boundingBox())!;
    const header = await page.locator("#app > header").boundingBox({ timeout: 1000 }).catch(() => null);
    expect(dialog.y).toBeGreaterThanOrEqual(header ? header.y + header.height : 1);
    expect(dialog.y + dialog.height).toBeLessThan(400);
    expect(dialog.x).toBeGreaterThan(0);
  });

test("on Linux the header bar has a shadow only while notes are under it", async ({ server, browser }) => {
  const page = await desktop(server, browser, systems.linux, { viewport: { width: 480, height: 400 } });
  const under = page.locator(".stage.under");
  const note = page.getByLabel("Note", { exact: true });
  await note.fill("note 0.");
  await note.press("Enter");
  await expect(page.locator(".bubble")).toHaveCount(1);
  await expect(under).toHaveCount(0);
  for (let i = 1; i < 12; i++) {
    await note.fill(`note ${i}.`);
    await note.press("Enter");
  }
  await expect(under).toHaveCount(1);
  await page.locator(".scroller").evaluate((e) => e.scrollTo(0, -1e6));
  await expect(under).toHaveCount(0);
});

test("on macOS the notes go on under the bars, but the first, the last and a found one aren't covered", async ({ server, browser }) => {
  const page = await desktop(server, browser, systems.macos, { viewport: { width: 480, height: 500 } });
  const note = page.getByLabel("Note", { exact: true });
  for (let i = 0; i < 20; i++) {
    await note.fill(`note ${i}.`);
    await note.press("Enter");
  }
  const box = async (selector: string) => (await page.locator(selector).boundingBox())!;
  const free = async (text: string) => {
    const bubble = (await page.locator(".bubble", { hasText: text }).boundingBox())!;
    const [header, footer] = [await box("#app > header"), await box("footer")];
    return bubble.y >= header.y + header.height && bubble.y + bubble.height <= footer.y;
  };
  await expect.poll(() => free("note 19.")).toBe(true);
  // The text field grows and the last note makes room for it.
  await note.fill("a\nb\nc\nd\ne");
  await expect.poll(() => free("note 19.")).toBe(true);
  await page.locator(".scroller").evaluate((e) => e.scrollTo(0, -1e6));
  await expect.poll(() => free("note 0.")).toBe(true);
  await page.getByRole("button", { name: "Search" }).click();
  await page.getByPlaceholder("Search messages and files").fill("note 9.");
  await page.getByPlaceholder("Search messages and files").press("Enter");
  await expect.poll(() => free("note 9.")).toBe(true);
  expect((await box(".scroller")).height).toBe(500);
});
