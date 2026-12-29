import { expect, type Browser, type Page } from "@playwright/test";
import { SEALED_FRAME } from "../src/lib/crypto";
import { address, CLOUD, Server, test } from "./server";

test.skip(!CLOUD, "needs the hosted service, see server.ts");

const MB = 1024 ** 2;
/** What the apps send at once. */
const PIECE = 127 * SEALED_FRAME;
const note = (p: Page) => p.getByLabel("Note", { exact: true });
const button = (p: Page, name: string | RegExp) => p.getByRole("button", { name, exact: true });
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
const toast = (p: Page, text: string | RegExp) => expect(p.getByText(text)).toBeVisible();
async function write(p: Page, text: string) {
  await note(p).fill(text);
  await button(p, "Save").click();
}
async function attach(p: Page, name: string, size: number) {
  await p.evaluate(([name, size]) => {
    const data = new DataTransfer();
    data.items.add(new File([new Uint8Array(size)], name));
    document.querySelector("textarea")!.dispatchEvent(new ClipboardEvent("paste", { clipboardData: data, bubbles: true, cancelable: true }));
  }, [name, size] as const);
  await button(p, "Save").click();
}
async function settings(p: Page, page: string) {
  await button(p, "Settings").click();
  await p.locator("dialog .row").filter({ hasText: new RegExp(`^${page}`) }).click();
}
/** The robots' check is Cloudflare's, so only one test loads the real one. */
const human = (p: Page) =>
  p.context().route("**/human", (r) => r.fulfill({ contentType: "text/html", body: `<script>parent.postMessage({ human: "test" }, "*")</script>` }));
async function signUp(p: Page, server: Server, email: string) {
  await button(p, "Create free account").click();
  await p.getByLabel("E-mail").fill(email);
  await button(p, "Send code").click();
  await p.getByLabel("Code").fill(await server.code(email));
  await button(p, "Continue").click();
  await p.getByLabel("Password, at least 8 characters").fill("password1");
  await button(p, "Create account").click();
  await note(p).waitFor();
}
const visit = async (browser: Browser, server: Server, options = {}) => {
  const page = await (await browser.newContext(options)).newPage();
  await page.goto(server.url);
  return page;
};
/** Without it, page.route() sees every request in WebKit too. */
const plain = { serviceWorkers: "block" } as const;
/** Ten files, which leave 34 MB of the 1 GB. */
async function fill(server: Server) {
  const { call, notes, auth } = await server.client();
  const size = 99 * MB;
  const piece = new Uint8Array(PIECE);
  const ids = Array.from({ length: 10 }, () => crypto.randomUUID());
  await Promise.all(ids.map(async (id) => {
    await call("POST", "/api/files", { id, size });
    for (let at = 0; at < size; at += PIECE) await call("PATCH", `/api/files/${id}?offset=${at}`, piece.subarray(0, size - at));
  }));
  for (const [i, id] of ids.entries()) {
    const m = crypto.randomUUID();
    const files = [{ id, key: "0".repeat(64), name: `old ${i}.bin`, mime: "application/octet-stream", size, width: null, height: null, duration: null, thumb: false }];
    await call("PUT", "/api/messages", { messages: [{ id: m, data: notes.seal(m, { body: `note ${i}`, files: files as any }), files: [id] }] });
  }
  return () => call("DELETE", "/api/account", { auth });
}

test("creates an account in the browser @phone", async ({ server, browser }) => {
  test.setTimeout(40_000);
  // Cloudflare refuses the other header from server.ts, so only the app's own requests get it.
  const page = await visit(browser, server, { ...plain, extraHTTPHeaders: {} });
  await page.route("**/api/**", (r) => r.continue({ headers: { ...r.request().headers(), ...server.headers } }));
  const email = `New.${server.name}`;
  await button(page, "Create free account").click();
  await page.getByLabel("E-mail").fill(email);
  await button(page, "Send code").click(); // with Cloudflare's own test for robots, which always passes
  await expect(page.getByText(email)).toBeVisible({ timeout: 15_000 });
  const code = await server.code(email);
  await page.getByLabel("Code").fill(code === "123456" ? "654321" : "123456");
  await button(page, "Continue").click();
  await expect(page.getByRole("alert")).toContainText("code");
  await page.getByLabel("Code").fill(`${code.slice(0, 3)} ${code.slice(3)}`);
  await button(page, "Continue").click();
  await page.getByLabel("Password, at least 8 characters").fill("password1");
  await button(page, "Create account").click();
  await write(page, "first");
  await expect(saved(page)).toHaveCount(1);

  server.name = email.toUpperCase(); // people don't remember how they wrote it
  const other = await server.device(browser);
  await expect(other.getByText("first")).toBeVisible();
  await settings(other, "Plan");
  await expect(other.getByText("of 1 GB used")).toBeVisible();
});

test("somebody who guesses passwords can't lock anybody out", async ({ server, browser }) => {
  test.setTimeout(40_000);
  const wrong = (from: object = server.headers!) => fetch(`${server.url}/api/login`, { method: "POST", headers: { "Content-Type": "application/json", ...from }, body: JSON.stringify({ name: server.name, auth: "0".repeat(64) }) });
  for (let i = 0; i < 5; i++) expect((await wrong()).status).toBe(401);
  expect((await wrong()).status).toBe(403);
  expect((await wrong(address())).status).toBe(401); // only that network
  const page = await visit(browser, server);
  let checks = 0;
  await human(page);
  page.on("request", (r) => void (r.url().endsWith("/human") && checks++));
  await button(page, "Sign in").click();
  await page.getByLabel("E-mail").fill(server.name);
  await page.getByLabel("Password").fill("password1");
  await button(page, "Sign in").click();
  await note(page).waitFor({ timeout: 15_000 });
  expect(checks).toBe(1);
});

test("a forgotten password needs a device with the key or an empty account", async ({ server, browser }) => {
  test.setTimeout(60_000); // every password is made slow to guess, several times here
  const mine = await server.device(browser);
  await write(mine, "secret");
  await expect(saved(mine)).toHaveCount(1);
  const before = await server.code();

  const page = await visit(browser, server);
  await human(page);
  await button(page, "Sign in").click();
  await button(page, "Forgot password").click();
  await page.getByLabel("E-mail").fill(server.name);
  await button(page, "Send code").click();
  await page.getByLabel("Code").fill(await server.code(server.name, before));
  await button(page, "Continue").click();
  await page.getByLabel("Password, at least 8 characters").fill("password2");
  await button(page, "Set password").click();
  await expect(page.getByRole("alert")).toContainText("Sign in first on a device", { timeout: 15_000 });

  await server.signIn(mine, "password2");
  await expect(mine.getByText("secret")).toBeVisible({ timeout: 15_000 });
  await button(page, "Sign in").click();
  await expect(page.getByText("secret")).toBeVisible({ timeout: 15_000 });

  // The same again, but the devices are gone.
  const last = await visit(browser, server, { extraHTTPHeaders: address() }); // too many attempts for one address
  await human(last);
  await button(last, "Sign in").click();
  await button(last, "Forgot password").click();
  await last.getByLabel("E-mail").fill(server.name);
  const used = await server.code();
  await button(last, "Send code").click();
  await last.getByLabel("Code").fill(await server.code(server.name, used));
  await button(last, "Continue").click();
  await last.getByLabel("Password, at least 8 characters").fill("password3");
  await button(last, "Set password").click();
  await button(last, "Start again without my notes").click();
  await button(last, "Delete all").click();
  await write(last, "again");
  await expect(saved(last)).toHaveCount(1);
  await expect(last.locator("article")).toHaveCount(1);
});

test("one device too many takes the place of another @phone", async ({ server, browser }) => {
  test.setTimeout(40_000);
  for (const name of ["Laptop", "Phone", "Tablet", "Work", "Old phone"]) await server.client(name);
  const page = await visit(browser, server);
  await server.signIn(page);
  await expect(page.getByText("Your plan has 5.")).toBeVisible();
  await button(page, "Sign out Old phone").click();
  await note(page).waitFor();
  await settings(page, "Devices");
  await expect(page.locator("dialog li")).toHaveCount(5);
  await expect(page.locator("dialog li").filter({ hasText: "Old phone" })).toHaveCount(0);
});

test("a full account asks before it deletes anything", async ({ server, browser }) => {
  test.setTimeout(60_000);
  const empty = await fill(server);
  const [page, other] = [await server.device(browser), await server.device(browser)];
  const dialog = page.locator("dialog");
  const removed = (p: Page) => p.getByText("Removed to make space");
  await expect(page.getByText("note 9")).toBeVisible();

  await attach(page, "beach.mp4", 40 * MB);
  await expect(dialog.getByRole("heading", { name: "Your 1 GB is full" })).toBeVisible();
  await expect(dialog).toContainText("beach.mp4 didn't fit. It's safe on this device until you decide.");
  await expect(dialog).toContainText("billed €10 a year, and nothing has to go.");
  await button(page, "Not now").click();
  await expect(removed(page)).toHaveCount(0);

  await button(page, "Make space").click();
  await button(page, "Delete the 2 oldest files").click();
  await expect(dialog).toHaveCount(0);
  for (const p of [page, other]) {
    await expect(removed(p)).toHaveCount(2);
    await expect(p.locator("article").filter({ hasText: "old 1.bin" })).toContainText("Removed to make space");
    await expect(p.locator("article").filter({ hasText: "old 2.bin" })).toContainText("MB");
    await expect(p.getByText("note 0")).toBeVisible();
  }
  await expect(other.getByText("beach.mp4")).toBeVisible();

  // The setting belongs to the account, so it's used on the other device too.
  await settings(page, "Plan");
  await page.getByLabel("Delete the oldest files").check();
  await expect(page.getByText("Deleted files can't be brought back.")).toBeVisible();
  for (const name of ["one.bin", "two.bin"]) {
    await attach(other, name, 99 * MB);
    await expect(page.getByText(name)).toBeAttached({ timeout: 20_000 });
  }
  await expect(removed(other)).toHaveCount(3);
  await expect(other.locator("dialog")).toHaveCount(0);

  await other.reload();
  await expect(removed(other)).toHaveCount(3);
  await empty(); // so it doesn't leave a gigabyte behind after every run
});

test("plans open from what the free one doesn't have @phone", async ({ server, browser }) => {
  test.setTimeout(60_000);
  const page = await server.device(browser, plain);
  await attach(page, "big.bin", 101 * MB);
  await page.context().route("**/plans.json", (r) => r.abort());
  await button(page, "See plans").click();
  await expect(page.getByRole("alert").filter({ hasText: "The plans can't be loaded" })).toBeVisible();
  await page.context().unroute("**/plans.json");
  await button(page, "Try again").last().click();
  await expect(page.getByRole("region", { name: /^Plus/ })).toContainText("€10 a year");
  await button(page, "Close").click();

  await attach(page, "small.txt", 5);
  await expect(saved(page)).toHaveCount(1);
  await page.locator("[data-file]", { hasText: "small.txt" }).dispatchEvent("contextmenu", { clientX: 50, clientY: 50, bubbles: true });
  await page.getByRole("menuitem", { name: "Public link" }).click();
  await toast(page, "Links are a Plus feature.");

  await page.context().route("**/api/checkout", (r) => r.fulfill({ json: { url: `${CLOUD}/icon.svg` } }));
  const opened = page.context().waitForEvent("page");
  await button(page, "Get Plus").click();
  await expect.poll(async () => (await opened).url()).toContain("/icon.svg");
  await server.pay("plus");
  await toast(page, "You're on Plus now");
  await expect(page.locator("dialog")).toHaveCount(0);
  await expect(saved(page)).toHaveCount(2, { timeout: 30_000 }); // the big one goes by itself
  await settings(page, "Plan");
  await expect(page.getByText(/Renews on/)).toBeVisible();
});

test("plans that can't be bought yet have no buttons", async ({ server, browser }) => {
  const page = await server.device(browser, plain);
  await page.context().route("**/plans.json", async (r) => r.fulfill({ json: { ...(await (await r.fetch()).json()), soon: "Coming soon" } }));
  await settings(page, "Plan");
  await button(page, "Get more space").click();
  await expect(page.getByText("Coming soon")).toHaveCount(2);
  await expect(button(page, "Get Plus")).toHaveCount(0);
});

test("another plan is paid only after a yes to its price @phone", async ({ server, browser }) => {
  const page = await server.device(browser, plain);
  await server.pay("plus");
  await settings(page, "Plan");
  await expect(page.getByText(/Renews on/)).toBeVisible();
  const sent: unknown[] = [];
  await page.context().route("**/api/checkout", (r) => {
    sent.push(r.request().postDataJSON());
    return r.fulfill({ json: sent.length < 3 ? { confirm: { text: "You pay €4.17 now", yes: "Pay €4.17 and switch" } } : { changed: true } });
  });
  await button(page, "Get more space").click();
  await button(page, "Get Power").click();
  await toast(page, "You pay €4.17 now");
  await button(page, "Cancel").click();
  await expect(button(page, "Get Power")).toBeEnabled();
  expect(sent).toEqual([{ plan: "power" }]);
  await button(page, "Get Power").click();
  await button(page, "Pay €4.17 and switch").click();
  await expect(page.getByRole("heading", { name: "Plans" })).toHaveCount(0);
  expect(sent.at(-1)).toEqual({ plan: "power", agreed: true });
});

test("says once that there were a lot of files", async ({ server, browser }) => {
  const page = await server.device(browser);
  const { call } = await server.client();
  const add = (n: number) => Promise.all(Array.from({ length: n }, () => call("POST", "/api/files", { id: crypto.randomUUID(), size: 100 })));
  await add(185);
  await toast(page, /You've added a lot of files today. About \d+ more will upload/);
  await add(15);
  await attach(page, "late.txt", 5);
  await toast(page, "Enough uploads for one day.");
  await write(page, "a note still works");
  await expect(saved(page)).toHaveCount(1);
  await expect(page.locator("article").filter({ hasText: "late.txt" }).getByRole("alert")).toHaveCount(0);
});

test("notes over the limit arrive later by themselves", async ({ server, browser }) => {
  const page = await server.device(browser, plain);
  const other = await server.device(browser);
  let tries = 0;
  const until = Date.now() + 4000;
  await page.context().route("**/api/messages", (r) => {
    if (r.request().method() !== "PUT") return r.continue();
    tries++;
    const refused = (m: { id: string }) => ({ id: m.id, status: 429, error: "Too much", kind: "changes", until });
    return Date.now() < until ? r.fulfill({ json: { messages: r.request().postDataJSON().messages.map(refused) } }) : r.continue();
  });
  await write(page, "one");
  await toast(page, "That's a lot of notes for one day.");
  await write(page, "two");
  await expect(other.getByText("two")).toBeVisible({ timeout: 10_000 });
  await expect(other.locator("article")).toHaveText([/one/, /two/]);
  expect(tries).toBe(2); // it waited, instead of trying all the time, and then both went together
});

test("a busy day of the whole service looks like being offline", async ({ server, browser }) => {
  const page = await visit(browser, server, plain);
  await page.clock.install();
  await page.reload();
  await server.signIn(page);
  await write(page, "before");
  await expect(saved(page)).toHaveCount(1);
  // What Cloudflare answers for the Worker. The app itself is made of static files and still opens.
  let busy = true;
  await page.route(/\/api\//, (r) => !busy ? r.continue() : r.fulfill({ status: 429, contentType: "text/html", body: "error code: 1027" }));
  await page.routeWebSocket(/\/api\/events/, (ws) => void (busy ? ws.close() : ws.connectToServer()));
  await page.reload();
  await expect(page.getByText("before")).toBeVisible();
  await toast(page, "Noteheim is having a busy day, and it's not you.");
  await write(page, "meanwhile");
  await expect(page.locator("article")).toHaveCount(2);
  busy = false;
  await page.clock.fastForward("24:00:00");
  await expect(saved(page)).toHaveCount(2);
});

test("the desktop app moves its notes to a new account", async ({ server, browser }) => {
  const page = await (await browser.newContext()).newPage();
  await human(page);
  const sockets: string[] = [];
  page.on("websocket", (w) => sockets.push(w.url()));
  await page.addInitScript(() => ((window as any).__TAURI__ = { core: { invoke: async () => null }, event: { listen: async () => {} } }));
  await page.goto(server.url);
  await button(page, "Use without an account").click();
  await write(page, "only here");
  await expect(saved(page)).toHaveCount(1);
  await button(page, "Settings").click();
  await button(page, "Set up sync").click();
  await expect(page.getByText("The notes on this device will be added to your account.")).toBeVisible();
  const email = `desktop.${server.name}`;
  await signUp(page, server, email);
  await expect(saved(page)).toHaveCount(1);
  await page.context().clearCookies(); // it signs in with its token only
  await page.reload();
  server.name = email;
  const other = await server.device(browser);
  await expect(other.getByText("only here")).toBeVisible();
  await write(other, "live");
  await expect(page.getByText("live")).toBeVisible();
  expect(sockets.length).toBeGreaterThan(1);
});

test("the desktop app's requests need no questions from the webview", async ({ server, browser, browserName }) => {
  // The app's page is on another origin. Chromium lets that reach this computer only with a permission.
  const context = await browser.newContext({ ...plain, extraHTTPHeaders: {}, ...(browserName === "chromium" && { permissions: ["local-network-access"] }) });
  await context.route("http://tauri.localhost/**", async (r) => {
    const res = await fetch(CLOUD + new URL(r.request().url()).pathname);
    return r.fulfill({ contentType: res.headers.get("content-type")!, body: Buffer.from(await res.arrayBuffer()) });
  });
  const page = await context.newPage();
  await page.addInitScript(() => ((window as any).__TAURI__ = { core: { invoke: async () => null }, event: { listen: async () => {} } }));
  await page.goto("http://tauri.localhost/");
  await server.signIn(page);
  await note(page).waitFor();
  const asked: string[] = [];
  page.on("request", async (r) => {
    const { pathname } = new URL(r.url());
    // These are what makes a webview ask first.
    if (/^\/(api|files|thumbs)\//.test(pathname) && (!/^(GET|POST)$/.test(r.method()) || (await r.headerValue("authorization")) || (await r.headerValue("content-type"))?.includes("json"))) asked.push(`${r.method()} ${pathname}`);
  });
  await write(page, "from the desktop");
  await expect(saved(page)).toHaveCount(1);
  await page.evaluate(() => localStorage.removeItem("renewed"));
  const me = page.waitForRequest("**/api/plain");
  await page.reload();
  expect((await me).postDataJSON()).toMatchObject({ method: "GET", path: "/api/me" });
  await write(page, "x".repeat(70_000)); // too long for it
  await expect(saved(page)).toHaveCount(2);
  expect(asked).toEqual([expect.stringMatching(/^PUT \/api\/messages$/)]);
});

test("coming back to the window keeps a connection that works", async ({ server, browser }) => {
  const context = await browser.newContext(plain);
  const page = await context.newPage();
  let [sockets, dead] = [0, false];
  await page.routeWebSocket(/api\/events/, (ws) => {
    sockets++;
    const cloud = ws.connectToServer();
    ws.onMessage((m) => void (dead || cloud.send(m)));
    cloud.onMessage((m) => void (dead || ws.send(m)));
  });
  await page.addInitScript(() => {
    let hidden = false;
    Object.defineProperty(document, "hidden", { get: () => hidden });
    (window as any).away = async () => {
      for (hidden of [true, false]) {
        document.dispatchEvent(new Event("visibilitychange"));
        await new Promise((r) => setTimeout(r, 1200));
      }
    };
  });
  await page.goto(server.url);
  await server.signIn(page);
  await note(page).waitFor();
  await expect.poll(() => sockets).toBe(1);
  await page.waitForTimeout(500);
  await page.evaluate(() => (window as any).away());
  await page.waitForTimeout(1000);
  expect(sockets).toBe(1);
  dead = true;
  await page.evaluate(() => (window as any).away());
  await expect.poll(() => sockets).toBeGreaterThan(1);
  dead = false;
});

test("a browser works without an account, in all its tabs, and moves the notes to one later @phone", async ({ server, browser }) => {
  test.setTimeout(40_000);
  const page = await visit(browser, server, { ...plain, extraHTTPHeaders: server.headers });
  await human(page);
  await button(page, "Use without an account").click();
  await expect(page.getByRole("alertdialog")).toContainText("only in this browser");
  await button(page, "Cancel").click();
  await button(page, "Use without an account").click();
  await button(page, "Continue").click();
  await write(page, "first");
  await expect(saved(page)).toHaveCount(1);

  const tab = await page.context().newPage();
  await tab.goto(server.url);
  await expect(tab.getByText("first")).toBeVisible();
  await write(tab, "second");
  await expect(page.locator("article")).toHaveText([/first/, /second/]);
  await write(page, "third");
  await expect(tab.locator("article")).toHaveText([/first/, /second/, /third/]);
  await expect(saved(tab)).toHaveCount(3);

  await button(page, "Settings").click();
  await expect(page.getByText("Your notes are only in this browser")).toBeVisible();
  await button(page, "Set up sync").click();
  const email = `browser.${server.name}`;
  const again = tab.waitForEvent("load");
  await signUp(page, server, email);
  await expect(saved(page)).toHaveCount(3);
  // The other tab has the account now too, and what it writes is sent.
  await again;
  await button(tab, "Settings").click();
  await expect(tab.getByText(`as ${email}`)).toBeVisible();
  await button(tab, "Close").click();
  await write(tab, "fourth");
  server.name = email;
  const other = await server.device(browser);
  await expect(other.locator("article")).toHaveText([/first/, /second/, /third/, /fourth/]);
});

test("a browser opens the web app of an own server @phone", async ({ server, browser }) => {
  const page = await visit(browser, server, plain);
  await page.route("https://notes.example.com/", (r) => r.fulfill({ contentType: "text/html", body: "my server" }));
  await button(page, "Use my own server").click();
  await page.getByLabel("Server address").fill("notes.example.com");
  await button(page, "Continue").click();
  await expect(page.getByText("my server")).toBeVisible();
});

test("deletes the account and signs out everywhere", async ({ server, browser }) => {
  const [page, other] = [await server.device(browser), await server.device(browser)];
  await write(page, "gone");
  await expect(other.getByText("gone")).toBeVisible();
  await settings(page, "Plan");
  await button(page, "Delete account").click();
  await page.getByLabel("Password").fill("wrong password");
  await button(page, "Delete my account").click();
  await expect(page.getByRole("alert")).toBeVisible();
  await page.getByLabel("Password").fill("password1");
  await button(page, "Delete my account").click();
  await toast(page, "Your account and everything in it was deleted");
  await expect(page.getByText("gone")).toHaveCount(0);
  await other.getByLabel("Password").waitFor();
  await server.signIn(other);
  await expect(other.getByRole("alert")).toBeVisible();
});

test("Power is paid by the month or by the year @phone", async ({ server, browser }) => {
  const page = await server.device(browser, plain);
  await server.pay("power");
  const sent: unknown[] = [];
  await page.context().route("**/api/checkout", (r) => {
    sent.push(r.request().postDataJSON());
    return r.fulfill({ json: sent.length < 2 ? { confirm: { text: "You pay €95 now", yes: "Pay €95 and switch" } } : { changed: true } });
  });
  await settings(page, "Plan");
  await expect(page.getByRole("heading", { name: "Power, €10 a month" })).toBeVisible();
  await button(page, "See plans").click();
  await button(page, "or €100 a year, 2 months free").click();
  await button(page, "Pay €95 and switch").click();
  await expect(page.getByRole("heading", { name: "Plans" })).toHaveCount(0);
  expect(sent).toEqual([{ plan: "power", yearly: true }, { plan: "power", yearly: true, agreed: true }]);

  await server.pay("power_year");
  await page.reload();
  await settings(page, "Plan");
  await expect(page.getByRole("heading", { name: "Power, €100 a year" })).toBeVisible();
  await button(page, "See plans").click();
  await expect(page.locator("#plan-power")).toContainText("€100 a year");
  await expect(button(page, "or €100 a year, 2 months free")).toHaveCount(0);
});
