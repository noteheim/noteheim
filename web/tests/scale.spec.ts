import { expect, type Page } from "@playwright/test";
import { DatabaseSync } from "node:sqlite";
import { join } from "node:path";
import { CLOUD, test, type Server } from "./server";

const COUNT = 100_000;
const MINUTES = 10 * 60_000;
const body = (i: number) => (i === 0 ? "the very first needle" : `note ${i} about ${["milk", "Žltý kôň", "an invoice", "the garden"][i % 4]}`);

/** Straight into the database, because so many requests would take minutes. */
async function fill(server: Server) {
  const { notes } = await server.client();
  const db = new DatabaseSync(join(server.dir, "noteheim.db"));
  db.exec("PRAGMA busy_timeout = 5000; BEGIN IMMEDIATE");
  const add = db.prepare("INSERT INTO message (id, user_id, thread_id, data, created_at, seq) SELECT ?, u.id, t.id, ?, ?, ? FROM user u JOIN thread t ON t.user_id = u.id");
  const start = Date.now() - COUNT * MINUTES;
  for (let i = 0; i < COUNT; i++) {
    const id = crypto.randomUUID();
    add.run(id, notes.seal(id, { body: body(i), files: [], preview: null }), start + i * MINUTES, i + 1);
  }
  db.exec(`UPDATE user SET last_seq = ${COUNT}; COMMIT`);
  db.close();
}

const stored = (page: Page) => page.evaluate(() => new Promise<number>((done) => {
  const open = indexedDB.open("noteheim");
  open.onsuccess = () => {
    const count = open.result.transaction("messages").objectStore("messages").count();
    count.onsuccess = () => (open.result.close(), done(count.result));
  };
}));

test("100,000 notes arrive, can be searched and don't slow the screen down", async ({ server, browser }) => {
  test.skip(!!CLOUD, "the notes are put straight into the server's database");
  test.setTimeout(180_000);
  await fill(server);
  const page = await server.device(browser);
  const notes = page.locator("article");
  await expect.poll(() => stored(page), { timeout: 90_000 }).toBe(COUNT);

  await page.reload();
  await expect(notes.last()).toContainText(body(COUNT - 1));
  await page.getByRole("button", { name: "Search" }).click();
  await page.getByRole("searchbox").fill("zlt kon");
  await expect(page.getByText("1 of 25000", { exact: true })).toBeVisible({ timeout: 30_000 });
  await page.getByRole("searchbox").fill("needle");
  await expect(page.getByText("1 of 1", { exact: true })).toBeVisible({ timeout: 30_000 });
  await expect(notes.filter({ hasText: body(0) })).toBeInViewport({ timeout: 30_000 });
  expect(await notes.count()).toBeLessThan(500);

  await page.getByRole("button", { name: "Go to the newest message" }).click();
  await expect(notes.last()).toContainText(body(COUNT - 1));
  await expect(notes.last()).toBeInViewport();
  expect(await notes.count()).toBeLessThan(500);
});

test("100,000 notes move to an account and new ones don't wait for them", async ({ server, browser }) => {
  test.skip(!!CLOUD, "it looks into the server's database");
  test.setTimeout(180_000);
  const page = await (await browser.newContext()).newPage();
  await page.addInitScript(() => {
    (window as any).__TAURI__ = { core: { invoke: async () => null }, event: { listen: async () => {} } };
  });
  await page.goto(server.url);
  await page.getByRole("button", { name: "Use without an account" }).click();
  await page.getByLabel("Note", { exact: true }).waitFor();
  await page.evaluate(({ COUNT, MINUTES }) => new Promise<void>((done) => {
    const open = indexedDB.open("noteheim");
    open.onsuccess = () => {
      const t = open.result.transaction("messages", "readwrite");
      const start = Date.now() - COUNT * MINUTES;
      for (let i = 0; i < COUNT; i++) t.objectStore("messages").put({ id: crypto.randomUUID(), body: `note ${i}`, created_at: start + i * MINUTES, edited_at: null, deleted: false, seq: 1, files: [], preview: null });
      t.oncomplete = () => (open.result.close(), done());
    };
  }), { COUNT, MINUTES });
  await page.reload();
  await page.getByRole("button", { name: "Settings" }).click();
  await page.getByRole("button", { name: "Set up sync" }).click();
  await server.connect(page);
  await server.signIn(page);

  const db = new DatabaseSync(join(server.dir, "noteheim.db"), { readOnly: true });
  const count = (where = "") => (db.prepare(`SELECT count(*) AS n FROM message ${where}`).get() as { n: number }).n;
  // With work that grows with the number of notes waiting, it would be a few dozen a second.
  await expect.poll(() => count(), { timeout: 90_000 }).toBeGreaterThan(3000);
  const from = Date.now();
  await page.getByLabel("Note", { exact: true }).fill("written meanwhile");
  await page.getByRole("button", { name: "Save", exact: true }).click();
  await expect(page.locator("article").last()).toContainText("written meanwhile");
  await expect.poll(() => count(`WHERE created_at >= ${from}`), { timeout: 10_000 }).toBe(1);
  expect(count()).toBeLessThan(COUNT);
  db.close();
});
