import { expect, type Browser, type BrowserContext, type Page } from "@playwright/test";
import { rmSync } from "node:fs";
import { CLOUD, Server, test } from "./server";

const note = (p: Page) => p.getByLabel("Note", { exact: true });
const bubbles = (p: Page) => p.locator("article");
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
async function write(p: Page, text: string) {
  await note(p).fill(text);
  await p.getByRole("button", { name: "Save", exact: true }).click();
}

/** The desktop app's page with a stand-in for its native part. */
async function open(context: BrowserContext, server: Server, before?: string) {
  const page = await context.newPage();
  await page.addInitScript((before) => {
    if (before) localStorage.setItem("snapshot", before);
    const w = window as any;
    w.files = [];
    const invoke = async (command: string, args: any, options?: any) => {
      if (command === "local_file") w.files.push({ ...options.headers, size: args.byteLength });
      if (command === "locate") return args.on ? { lat: 48.14861, lon: 17.1077, acc: 8 } : null; // on a Mac, which WebKit says to be
      return command === "preview" ? { title: "A page", description: "" } : null;
    };
    w.__TAURI__ = { core: { invoke }, event: { listen: async () => {} } };
  }, before);
  await page.goto(server.url);
  return page;
}
async function start(browser: Browser, server: Server) {
  const page = await open(await browser.newContext(), server);
  await page.getByRole("button", { name: "Use without an account" }).click();
  await note(page).waitFor();
  return page;
}
async function connect(page: Page, server: Server) {
  await server.connect(page);
  await server.signIn(page);
}
async function setUpSync(page: Page, server: Server) {
  await page.getByRole("button", { name: "Settings" }).click();
  await page.getByRole("button", { name: "Set up sync" }).click();
  await connect(page, server);
}
const bodies = (p: Page) => p.locator("article .text").evaluateAll((all) => all.map((e) => [...e.childNodes].filter((n) => !(n as Element).matches?.(".stamp")).map((n) => n.textContent).join("").trim()));
const menu = async (p: Page, text: string, item: string) => {
  await bubbles(p).filter({ hasText: text }).click({ button: "right" });
  await p.getByRole("menuitem", { name: item }).click();
};

async function paste(page: Page) {
  await page.evaluate(async () => {
    const c = document.createElement("canvas");
    [c.width, c.height] = [1200, 800];
    const x = c.getContext("2d")!;
    for (let j = 0; j < 4000; j++) (x.fillStyle = `hsl(${j % 360} 70% 60%)`), x.fillRect((j * 73) % 1200, (j * 191) % 800, 90, 90);
    const data = new DataTransfer();
    data.items.add(new File([await new Promise<Blob>((r) => c.toBlob((b) => r(b!)))], "photo.png", { type: "image/png" }));
    data.items.add(new File(["hello"], "a b.txt", { type: "text/plain" }));
    document.querySelector("textarea")!.dispatchEvent(new ClipboardEvent("paste", { clipboardData: data, bubbles: true, cancelable: true }));
  });
  await page.getByRole("button", { name: "Save", exact: true }).click();
}
const loaded = (p: Page) => expect.poll(() => p.getByRole("img", { name: /^photo\./ }).evaluate((i: HTMLImageElement) => i.naturalWidth)).toBeGreaterThan(0);

test("the desktop app works without a server and moves everything to one later", async ({ server, browser, browserName, playwright }) => {
  await server.seed(1, () => "from the server");
  // With a profile on the disk, like the app has. WebKit doesn't store files in a private window.
  const context = await playwright[browserName].launchPersistentContext("");
  const app = await open(context, server);
  const requests: string[] = [];
  app.on("request", (r) => /\/(api|files|thumbs)\//.test(r.url()) && requests.push(r.url()));
  await app.clock.setFixedTime(new Date("2026-03-04T10:00"));
  await app.getByRole("button", { name: "Use without an account" }).click();
  await write(app, "first");
  await write(app, "secnd");
  await write(app, "third");
  await expect(saved(app)).toHaveCount(3);
  await app.clock.setFixedTime(new Date("2026-03-05T10:00"));
  await paste(app);
  await write(app, "https://example.com");
  await expect(app.getByText("A page")).toBeVisible();
  await menu(app, "secnd", "Edit");
  await note(app).fill("second");
  await note(app).press("Enter");
  await menu(app, "third", "Delete");
  await app.getByRole("button", { name: "Delete", exact: true }).click();
  await expect(saved(app)).toHaveCount(4);
  await expect(app.getByText("Connecting")).toHaveCount(0);

  await app.reload();
  await expect(saved(app)).toHaveCount(4);
  await expect(app.getByText("second")).toBeVisible();
  await loaded(app);
  await app.getByRole("button", { name: "Save a b.txt" }).click();
  await expect.poll(() => app.evaluate(() => (window as any).files)).toEqual([{ name: "a%20b.txt", open: "false", size: 5 }]);
  await app.getByRole("button", { name: "Search" }).click();
  await app.getByPlaceholder("Search messages and files").fill("a b.txt");
  await expect(app.getByRole("status")).toHaveText("1 of 1");
  await app.getByRole("button", { name: "Close search" }).click();
  expect(requests).toEqual([]);

  // Changing one's mind is possible until the last step.
  await app.getByRole("button", { name: "Settings" }).click();
  await app.getByRole("button", { name: "Set up sync" }).click();
  await app.getByRole("button", { name: "Back to my notes" }).click();
  await expect(bubbles(app)).toHaveCount(4);
  await setUpSync(app, server);
  await expect(saved(app)).toHaveCount(5);

  const other = await server.device(browser);
  for (const page of [app, other]) {
    await expect(bubbles(page)).toHaveCount(5);
    expect((await bodies(page)).slice(0, 2)).toEqual(["first", "second"]);
    await expect(bubbles(page).last()).toContainText("from the server");
    await expect(page.locator("section")).toHaveCount(3); // two days in March and today
    await loaded(page);
  }
  await write(app, "synced");
  await expect(other.getByText("synced")).toBeVisible();
  await app.reload();
  await expect(saved(app)).toHaveCount(6);
  await context.close();
});

test("a reminder rings without a server and then on the other device", async ({ server, browser }) => {
  const app = await start(browser, server);
  await write(app, "call home");
  await write(app, "over");
  await expect(saved(app)).toHaveCount(2);
  const at = Date.now() + 24 * 3600_000;
  // Straight into the database, the dialog itself is covered in reminders.spec.ts.
  await app.evaluate(async (at) => {
    const db = await new Promise<IDBDatabase>((r) => { const q = indexedDB.open("noteheim"); q.onsuccess = () => r(q.result); });
    const store = db.transaction("messages", "readwrite").objectStore("messages");
    const all = await new Promise<any[]>((r) => { const q = store.getAll(); q.onsuccess = () => r(q.result); });
    for (const m of all) store.put({ ...m, remind_at: m.body === "over" ? 1000 : at });
    await new Promise((r) => (store.transaction.oncomplete = r));
  }, at);
  await app.reload();
  await expect(app.getByTitle("Reminder")).toHaveCount(2);
  await setUpSync(app, server);
  await expect(saved(app)).toHaveCount(2);
  const other = await server.device(browser);
  await expect(bubbles(other)).toHaveCount(2);
  await expect(bubbles(other).filter({ hasText: "call home" }).getByTitle("Reminder")).toBeVisible();
  await expect(other.getByTitle("Reminder")).toHaveCount(1);
});

test("the archive moves to a server too", async ({ server, browser }) => {
  const app = await start(browser, server);
  for (const text of ["here", "put away"]) await write(app, text);
  await expect(saved(app)).toHaveCount(2);
  await menu(app, "put away", "Archive");
  await expect(bubbles(app)).toHaveCount(1);
  await setUpSync(app, server);
  await expect(saved(app)).toHaveCount(1);
  const other = await server.device(browser);
  for (const page of [app, other]) {
    await expect(bubbles(page)).toHaveText([/here/]);
    await page.getByRole("button", { name: "Search", exact: true }).click();
    await page.getByRole("button", { name: "Archive", exact: true }).click();
    await expect(bubbles(page)).toHaveText([/put away/]);
  }
});

test("notes survive when the app is closed in the middle of the sign-in", async ({ server, browser }) => {
  const app = await start(browser, server);
  for (const text of ["one", "two", "three"]) await write(app, text);
  await expect(saved(app)).toHaveCount(3);
  await expect.poll(() => app.evaluate(() => JSON.parse(localStorage.getItem("snapshot")!)?.messages.length)).toBe(3);
  const before = await app.evaluate(() => localStorage.getItem("snapshot")!);
  // In the cloud the desktop app sends them through /api/plain.
  const sending = /\/api\/(messages|plain)$/;
  await app.context().route(sending, (r) => /PUT.*\/api\/messages/.test(r.request().method() + r.request().url() + r.request().postData()) ? r.abort() : r.continue());
  await setUpSync(app, server);
  await expect(app.getByTitle("Waiting to be saved")).toHaveCount(3);
  await app.close();

  // The database has been converted, but the app doesn't know about the account yet.
  const again = await open(app.context(), server, before);
  await expect(saved(again)).toHaveCount(3);
  expect(await bodies(again)).toEqual(["one", "two", "three"]);
  await app.context().unroute(sending);
  await setUpSync(again, server);
  await expect(saved(again)).toHaveCount(3);
  const other = await server.device(browser);
  await expect(bubbles(other)).toHaveCount(3);
  expect(await bodies(other)).toEqual(["one", "two", "three"]);
});

test("a server with another version doesn't get the notes", async ({ server, browser }) => {
  const app = await start(browser, server);
  await write(app, "mine");
  await expect(saved(app)).toHaveCount(1);
  await app.route("**/api/status", async (r) => {
    const response = await r.fetch();
    const { api, ...old } = await response.json();
    await r.fulfill({ response, json: old });
  });
  await app.getByRole("button", { name: "Settings" }).click();
  await app.getByRole("button", { name: "Set up sync" }).click();
  await server.connect(app);
  await expect(app.getByRole("alert")).toContainText("This app and the server have different versions. Update both.");
  await app.getByRole("button", { name: "Back", exact: true }).click();
  await app.getByRole("button", { name: "Back to my notes" }).click();
  await expect(saved(app)).toHaveCount(1);
});

test("notes go to another server only from a device without one", async ({ server, browser }) => {
  test.skip(!!CLOUD, "there is only one cloud");
  const app = await start(browser, server);
  await write(app, "deleted before signing in");
  await expect(saved(app)).toHaveCount(1);
  await app.getByRole("button", { name: "Settings" }).click();
  await app.getByRole("button", { name: "Delete all notes on this device" }).click();
  await app.getByRole("button", { name: "Delete all", exact: true }).click();
  await connect(app, server);
  await write(app, "only on the first");
  await expect(saved(app)).toHaveCount(1);
  const other = await server.device(browser);
  await expect(bubbles(other)).toHaveCount(1);
  expect(await bodies(other)).toEqual(["only on the first"]);

  await app.getByRole("button", { name: "Settings" }).click();
  await app.getByRole("button", { name: "Sign out", exact: true }).click();
  await app.getByLabel("Server address").waitFor();
  // At the same address, because the page in this test comes from the server and can't reach any other.
  await server.stop();
  const second = new Server();
  second.port = server.port;
  await second.start();
  try {
    await connect(app, second);
    await write(app, "only on the second");
    await expect(saved(app)).toHaveCount(1);
    const another = await second.device(browser);
    await expect(bubbles(another)).toHaveCount(1);
    expect(await bodies(another)).toEqual(["only on the second"]);
  } finally {
    await second.stop();
    rmSync(second.dir, { recursive: true, force: true });
  }
});

test("a live location without an account never leaves the device", async ({ server, browser }) => {
  const context = await browser.newContext({ serviceWorkers: "block", permissions: ["geolocation"], geolocation: { latitude: 48.14861, longitude: 17.1077, accuracy: 8 } });
  await context.route("https://tiles.openfreemap.org/**", (r) => r.fulfill({ headers: { "Access-Control-Allow-Origin": "*" }, body: "" }));
  const app = await open(context, server);
  await app.getByRole("button", { name: "Use without an account" }).click();
  await note(app).waitFor();
  const requests: string[] = [];
  app.on("request", (r) => /\/api\//.test(r.url()) && requests.push(r.url()));
  await app.getByRole("button", { name: "Add", exact: true }).click();
  await app.getByRole("menuitem", { name: "Location" }).click();
  await app.getByRole("button", { name: "15 min" }).click();
  await expect(bubbles(app)).toContainText("Updated just now");
  await expect(saved(app)).toHaveCount(1);
  await bubbles(app).locator("strong").click({ button: "right" });
  await expect(app.getByRole("menuitem", { name: "Copy maps link" })).toBeVisible();
  await expect(app.getByRole("menuitem", { name: "Public link" })).toHaveCount(0);
  await app.getByRole("menuitem", { name: "Stop sharing" }).click();
  await expect(bubbles(app)).toContainText("Ended");
  expect(requests).toEqual([]);
});
