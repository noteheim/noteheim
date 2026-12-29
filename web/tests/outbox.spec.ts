import { expect, type Page } from "@playwright/test";
import { CLOUD, test } from "./server";

const bubbles = (p: Page) => p.locator("article");
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
async function write(p: Page, text: string) {
  await p.getByLabel("Note", { exact: true }).fill(text);
  await p.getByRole("button", { name: "Save", exact: true }).click();
}
/** With a service worker, WebKit wouldn't let route() see the requests. */
const plain = { serviceWorkers: "block" } as const;

test("texts written offline go in one request, and a refused one doesn't stop the others", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser, plain), await server.device(browser)];
  await a.context().setOffline(true);
  for (const text of ["one", "two", "three"]) await write(a, text);
  await expect(bubbles(a)).toHaveCount(3);
  const sent: number[] = [];
  await a.context().route("**/api/messages", async (r) => {
    if (r.request().method() !== "PUT") return r.continue();
    const { messages, from } = r.request().postDataJSON();
    sent.push(messages.length);
    if (sent.length > 1) return r.continue();
    const [one, two, three] = messages;
    const response = await r.fetch({ postData: JSON.stringify({ messages: [one, three], from }) });
    const answers = (await response.json()).messages;
    await r.fulfill({ response, json: { messages: [answers[0], { id: two.id, status: 413, error: "This note is too long" }, answers[1]] } });
  });
  await a.context().setOffline(false);
  await expect(saved(a)).toHaveCount(2);
  await expect(bubbles(a).filter({ hasText: "two" }).getByRole("alert")).toContainText("This note is too long");
  await expect(bubbles(b)).toHaveCount(2);
  expect(sent).toEqual([3]);
  // It stays until somebody decides, also when the app is opened again.
  await a.reload();
  await bubbles(a).filter({ hasText: "two" }).getByRole("button", { name: "Try again" }).click();
  await expect(saved(a)).toHaveCount(3);
  await expect(bubbles(b)).toHaveText([/one/, /three/, /two/]);
  expect(sent).toEqual([3, 1]);
});

async function change(p: Page, text: string) {
  await bubbles(p).first().getByRole("button", { name: "Message options" }).click();
  await p.getByRole("menuitem", { name: "Edit" }).click();
  await p.getByLabel("Note", { exact: true }).fill(text);
  await p.keyboard.press("Enter");
}

test("a change of a note that was deleted elsewhere becomes a new note", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  await write(a, "shopping");
  await expect(bubbles(b)).toHaveCount(1);
  await a.context().setOffline(true);
  await change(a, "shopping: milk");
  await change(a, "shopping: milk, eggs");
  await bubbles(b).getByRole("button", { name: "Message options" }).click();
  await b.getByRole("menuitem", { name: "Delete" }).click();
  await b.getByRole("alertdialog").getByRole("button", { name: "Delete" }).click();
  await expect(bubbles(b)).toHaveCount(0);
  await a.context().setOffline(false);
  await expect(a.getByText("What you wrote is a new note")).toBeVisible();
  for (const p of [a, b]) await expect(bubbles(p)).toHaveText([/shopping: milk, eggs/]);
  await expect(saved(a)).toHaveCount(1);
});

test("a refused change stays until somebody decides", async ({ server, browser }) => {
  const page = await server.device(browser, plain);
  await write(page, "short");
  await expect(saved(page)).toHaveCount(1);
  let refuse = true;
  await page.context().route("**/api/messages/*", (r) => (refuse ? r.fulfill({ status: 413, json: { error: "This note is too long" } }) : r.continue()));
  await change(page, "too long");
  await expect(bubbles(page).getByRole("alert")).toContainText("This note is too long");
  await expect(bubbles(page)).toContainText("too long");
  // Another change takes its place.
  refuse = false;
  await change(page, "shorter");
  await expect(saved(page)).toHaveCount(1);
  await expect(bubbles(page).getByRole("alert")).toHaveCount(0);
  await expect(bubbles(page)).toContainText("shorter");
});

test("a change of an old version is made again with the new one", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser, plain), await server.device(browser)];
  await write(a, "List\n- [ ] tea\n- [ ] milk\n- [ ] rice");
  await expect(bubbles(b).getByRole("checkbox")).toHaveCount(3);
  await expect(saved(a)).toHaveCount(1);
  const answers: string[] = [];
  a.on("response", async (r) => r.request().method() === "PATCH" && answers.push((await r.json()).data ? "newer" : "saved"));
  // It doesn't hear of the other change before it sends its own.
  await a.context().setOffline(true);
  await bubbles(a).getByText("tea").click();
  await bubbles(b).getByText("rice").click();
  await expect(saved(b)).toHaveCount(1);
  await a.context().route("**/api/messages/*", async (r) => (await new Promise((done) => setTimeout(done, 100)), r.continue()));
  await a.context().setOffline(false);
  for (const p of [a, b]) {
    await expect(bubbles(p).getByRole("checkbox", { name: "tea" })).toBeChecked();
    await expect(bubbles(p).getByRole("checkbox", { name: "rice" })).toBeChecked();
    await expect(bubbles(p).getByRole("checkbox", { name: "milk" })).not.toBeChecked();
  }
  await expect(saved(a)).toHaveCount(1);
  // Whichever was first: the socket with the new version, or the request.
  expect(["saved", "newer,saved"]).toContain(answers.join());
});

/** Puts the notes of this origin into a database like the one of version 0.2, with something unsent. Returns after it was closed. */
const downgrade = (page: Page) => page.evaluate(async () => {
  const done = <T>(r: IDBRequest<T>) => new Promise<T>((resolve, reject) => ((r.onsuccess = () => resolve(r.result)), (r.onerror = () => reject(r.error))));
  const names = ["messages", "outbox", "uploads", "meta"];
  const now = await done(indexedDB.open("noteheim"));
  const all: Record<string, [IDBValidKey, any][]> = {};
  for (const name of names) {
    const store = () => now.transaction(name).objectStore(name);
    const keys = await done(store().getAllKeys());
    const values = await done(store().getAll());
    all[name] = keys.map((k, i) => [k, values[i]]);
  }
  now.close();
  await done(indexedDB.deleteDatabase("noteheim"));
  const open = indexedDB.open("noteheim", 1);
  open.onupgradeneeded = () => {
    open.result.createObjectStore("messages", { keyPath: "id" }).createIndex("created_at", "created_at");
    open.result.createObjectStore("outbox", { keyPath: "n" });
    open.result.createObjectStore("uploads");
    open.result.createObjectStore("meta");
  };
  const old = await done(open);
  const t = old.transaction(names, "readwrite");
  const at = Date.now();
  for (const name of names) for (const [key, value] of all[name]) t.objectStore(name).put(name === "messages" ? { edited_at: null, deleted: false, ...value } : value, ...(name === "messages" || name === "outbox" ? [] : [key]));
  const [[, first]] = all.messages;
  t.objectStore("messages").put({ ...first, edited_at: null, deleted: false, remind_at: at + 24 * 3600_000 });
  t.objectStore("outbox").put({ n: at * 1000, created_at: at, kind: "create", id: crypto.randomUUID(), body: "unsent", files: [], lane: "text" });
  t.objectStore("outbox").put({ n: at * 1000 + 1, created_at: at, kind: "edit", id: first.id, body: `${first.body}, edited`, files: [], lane: "text" });
  await new Promise((r) => (t.oncomplete = r));
  old.close();
  localStorage.setItem("draft", "half a tho");
  localStorage.setItem("snippet", JSON.stringify({ id: crypto.randomUUID(), base: null, body: "# Rules\n\nnot closed yet" }));
});

for (const account of [true, false]) {
  test(`nothing is lost after an update from 0.2, ${account ? "with" : "without"} an account`, async ({ server, browser }) => {
    const context = await browser.newContext(plain);
    if (!account) await context.addInitScript(() => ((window as any).__TAURI__ = { core: { invoke: async () => null }, event: { listen: async () => {} } }));
    const page = await context.newPage();
    await page.goto(server.url);
    if (account) await server.signIn(page);
    else await page.getByRole("button", { name: "Use without an account" }).click();
    await write(page, "milk");
    await expect(saved(page)).toHaveCount(1);
    await page.waitForTimeout(300); // the snapshot is written a moment later
    await page.goto(`${server.url}/icon.svg`); // the same storage, but without the app
    await downgrade(page);
    await page.goto(server.url);
    const everything = async (p: Page) => {
      await expect(saved(p)).toHaveCount(3);
      await expect(bubbles(p).filter({ hasText: "milk, edited" }).getByTitle("Reminder")).toHaveCount(1);
      await expect(bubbles(p).filter({ hasText: "unsent" })).toHaveCount(1);
      await expect(bubbles(p).filter({ hasText: "not closed yet" })).toHaveCount(1);
    };
    await everything(page);
    await expect(page.getByLabel("Note", { exact: true })).toHaveValue("half a tho");
    await page.reload();
    await everything(page);
    if (account) await everything(await server.device(browser));
  });
}

test("one tab too many doesn't push out the next one", async ({ server, browser }) => {
  test.skip(!!CLOUD, "the cloud counts connections in another way");
  const [a, b] = [await server.device(browser), await server.device(browser)];
  let opened = 0;
  a.on("websocket", () => opened++);
  await a.evaluate(() => { for (let i = 0; i < 20; i++) new WebSocket(`${location.origin.replace("http", "ws")}/api/events?since=0&as=${i}`); });
  await expect(a.getByText("Connecting")).toBeVisible();
  await a.waitForTimeout(3000);
  expect(opened).toBe(20);
  // What the app does when somebody comes back to it.
  await a.evaluate(() => dispatchEvent(new Event("online")));
  await write(b, "still here");
  await expect(bubbles(a)).toHaveText([/still here/]);
  expect(opened).toBe(21);
});
