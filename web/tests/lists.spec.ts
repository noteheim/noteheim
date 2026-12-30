import { expect, type Browser, type Page } from "@playwright/test";
import { readable, written } from "../src/lib/geo";
import { formatList, merge, parseList, pasted, retick, tidy } from "../src/lib/list";
import type { Op } from "../src/lib/types";
import { CLOUD, test } from "./server";

/** "milk, *bread" is a checklist where bread is ticked. "Shopping: milk" has a title. */
const list = (short: string) => {
  const [, title, rest] = /^(?:(\w+): ?)?(.*)$/.exec(short)!;
  return [...(title ? [title] : []), ...rest.split(", ").map((s) => (s.startsWith("*") ? `- [x] ${s.slice(1)}` : `- [ ] ${s}`))].join("\n");
};

/** The same cases are in the Android tests. */
const CASES: [what: string, base: string, mine: string, theirs: string, result: string][] = [
  ["two ticks", "a1, b2, c3", "*a1, b2, c3", "a1, b2, *c3", "*a1, b2, *c3"],
  ["a tick and a new text", "milk, bread", "*milk, bread", "oat milk, bread", "*oat milk, bread"],
  ["a tick and an untick", "*milk, bread", "milk, bread", "*milk, *bread", "milk, *bread"],
  ["a move and a tick", "a1, b2, c3", "c3, a1, b2", "a1, *b2, c3", "c3, a1, *b2"],
  ["a move and an addition", "a1, b2, c3", "c3, a1, b2", "a1, b2, d4, c3", "c3, a1, b2, d4"],
  ["additions at the end", "a1", "a1, mine", "a1, theirs", "a1, mine, theirs"],
  ["additions in the middle", "a1, b2", "a1, mine, b2", "a1, b2, theirs", "a1, mine, b2, theirs"],
  ["the same addition", "a1", "a1, milk", "a1, bread, *milk", "a1, bread, *milk"],
  ["the same item twice", "a1", "a1, milk, milk", "a1, milk", "a1, milk, milk"],
  ["a deletion and a tick", "a1, b2", "b2", "*a1, b2", "b2"],
  ["a deletion and a new text", "milk, bread", "bread", "oat milk, bread", "oat milk, bread"],
  ["a new text and a deletion", "milk, bread", "oat milk, bread", "bread", "oat milk, bread"],
  ["two new texts", "milk", "oat milk", "milk 2x", "oat milk"],
  ["something else in its place isn't ticked", "milk, bread", "milk, eggs", "milk, *bread", "milk, eggs"],
  ["a title and a tick", "Shopping: a1", "Shop: a1", "Shopping: *a1", "Shop: *a1"],
  ["everything deleted", "a1, b2", "", "a1, *b2", ""],
  ["a list that was empty", "", "milk", "eggs", "milk, eggs"],
];

test("changes of a checklist are merged by item", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  for (const [what, base, mine, theirs, result] of CASES) {
    const [b, m, t, r] = [base, mine, theirs, result].map(list);
    expect(merge(b, m, t), what).toBe(r);
    // The answer of the server got lost, and the same change is sent again.
    expect(merge(b, m, r), `${what}, repeated`).toBe(r);
  }
  // A line from an app that doesn't know checklists.
  expect(merge("- [ ] a1", "- [x] a1", "- [ ] a1\ncall mum")).toBe("- [x] a1\ncall mum");
  const op = { kind: "edit", quiet: true, id: "a", base: list("a1, b2"), body: list("*a1, b2") } as Op;
  expect(written(list("a1, *b2"), op)).toBe(list("*a1, *b2"));
});

test("whatever people do at once, everybody ends with the same checklist", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  let seed = 7;
  const random = (n: number) => (seed = (seed * 48271) % 2147483647) % n;
  let added = 0;
  const change = (body: string) => {
    const { rows } = parseList(body)!;
    const at = random(rows.length);
    const what = random(6);
    if (what < 2) rows[at].done = !rows[at].done;
    else if (what === 2) rows.splice(at, 0, { text: `new ${++added}`, done: false });
    else if (what === 3) rows.push({ text: `last ${++added}`, done: false });
    else if (what === 4 && rows.length > 2) rows.splice(at, 1);
    else rows.splice(random(rows.length), 0, ...rows.splice(at, 1));
    return formatList({ title: "", rows });
  };
  for (let round = 0; round < 3000; round++) {
    const base = list("milk, *bread, eggs, two apples, coffee");
    let [note, copy] = [base, base];
    for (let i = random(4); i >= 0; i--) note = change(note);
    for (let i = random(4); i >= 0; i--) copy = change(copy);
    const both = merge(base, note, copy);
    // The note is saved and then the app is closed, so another device does it again.
    // Only the order can be another one, if both have changed it.
    const lines = (s: string) => s.split("\n").sort();
    expect(lines(merge(base, both, copy))).toEqual(lines(both));
    const texts = (s: string) => parseList(s)!.rows.map((r) => r.text);
    expect(new Set(texts(both)).size).toBe(texts(both).length);
    for (const t of [...texts(note), ...texts(copy)]) if (/^(new|last)/.test(t)) expect(texts(both)).toContain(t);
  }
});

test("a checklist is a note that other apps can read", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  const body = "Shopping\n- [ ] milk\n- [x] bread";
  expect(parseList(body)).toEqual({ title: "Shopping", rows: [{ text: "milk", done: false }, { text: "bread", done: true }] });
  expect(formatList(parseList(body)!)).toBe(body);
  expect(readable(body)).toBe("Shopping\nmilk\nbread");
  expect(parseList("Shopping\ncall mum\n- [ ] milk")!.rows[0]).toEqual({ text: "call mum", done: null });
  expect(parseList("- [ ]")!.rows).toEqual([{ text: "", done: false }]);
  for (const other of ["", "milk", "- milk\n- bread", "[x] milk", "a\nb\nc\nd\n- [ ] milk", "geo:1,2"]) expect(parseList(other), other).toBeNull();
  expect(formatList(tidy({ title: " ", rows: [{ text: " ", done: true }] }))).toBe("- [ ] ");
  expect(tidy({ title: "", rows: [{ text: "a ", done: true }, { text: "", done: false }] }).rows).toEqual([{ text: "a", done: true }]);
});

test("ticks stay with their lines", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  const rows = (short: string) => short.split(",").map((s) => ({ text: s.replace("*", ""), done: s.startsWith("*") }));
  const cases: [string, string, string][] = [
    ["*milk,bread", "milk,,bread", "*milk,,bread"], // Enter at the end
    ["*milk,bread", ",milk,bread", ",*milk,bread"], // at the start
    ["*milk,bread", "mi,lk,bread", "*mi,lk,bread"], // and in the middle
    ["*milk,bread", "milkbread", "*milkbread"],
    ["milk,*bread", "milk x,bread", "milk x,*bread"],
    ["a,*b,c", "a,c", "a,c"],
    ["a,*b", "a,x,y,b", "a,x,y,*b"],
    ["*a", "", ""],
  ];
  for (const [before, now, after] of cases) expect(retick(rows(before), now.split(",")), `${before} > ${now}`).toEqual(rows(after));
  expect(pasted("- [x] milk\n* bread\n• eggs\n☑ tea\n[ ] 2 apples\n-5 °C\n").map((r) => (r.done ? "*" : "") + r.text)).toEqual(["*milk", "bread", "eggs", "*tea", "2 apples", "-5 °C"]);
  // Pages and others have a line break of their own inside of a paragraph.
  const soft = formatList({ title: "", rows: pasted("- [x] milk\u2028from the farm") });
  expect(parseList(soft)?.rows).toEqual([{ text: "milk\u2028from the farm", done: true }]);
});

/* ---------- In the app ---------- */

const card = (p: Page) => p.locator("article").last();
/** Not in a dialog that is still fading. */
const here = (p: Page) => p.locator(":not(dialog:not([open]) *)");
const field = (p: Page) => p.getByLabel("Items, one on each line").and(here(p));
const title = (p: Page) => p.getByLabel("Title").and(here(p));
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
/** What a card or an open page says, in the same short form. */
const shown = (p: Page, where = card(p)) =>
  expect.poll(async () => (await where.locator("li").evaluateAll((all) => all.map((li) => (li.querySelector("input")?.checked ? "*" : "") + li.textContent!.trim()))).join(", "));
const typed = (p: Page) =>
  expect.poll(() => p.locator(".line").evaluateAll((all) => all.map((l) => (l.querySelector("input")!.checked ? "*" : "") + l.querySelector("span")!.textContent).join(", ")));

async function open(p: Page) {
  await p.getByRole("button", { name: "Add", exact: true }).click();
  await p.getByRole("menuitem", { name: "Checklist" }).click();
  await expect(field(p)).toBeFocused();
}
async function create(p: Page, title: string, ...items: string[]) {
  await open(p);
  await p.keyboard.type(items.join("\n"));
  await p.getByLabel("Title").fill(title);
  await p.getByRole("button", { name: "Done" }).click();
  await expect(saved(p)).toHaveCount(1);
}
async function menu(p: Page, item: string) {
  await card(p).locator("strong").click({ button: "right" });
  await p.getByRole("menuitem", { name: item, exact: true }).click();
}

test("a checklist is written line by line @phone", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  await open(a);
  await a.keyboard.type("milk");
  await a.keyboard.press("Enter");
  await a.keyboard.press("Enter"); // no second empty one
  await a.keyboard.type("bread");
  await a.keyboard.press("Enter");
  await a.keyboard.press("Backspace");
  await a.keyboard.type(", dark");
  await typed(a).toBe("milk, bread, dark");
  await a.getByRole("checkbox", { name: "milk" }).click();
  await a.keyboard.press("Enter");
  await a.keyboard.type("eggs");
  await typed(a).toBe("*milk, bread, dark, eggs");
  await a.keyboard.press("Alt+ArrowUp");
  await a.keyboard.type("!");
  await typed(a).toBe("*milk, eggs!, bread, dark");
  // It is there while it's still open here.
  await shown(b).toBe("*milk, eggs!, bread, dark");
  await title(a).fill("Shopping");
  await title(a).press("Enter");
  await expect(field(a)).toBeFocused();
  await a.getByRole("button", { name: "Done" }).click();
  await expect(a.getByRole("dialog")).toHaveCount(0);
  await expect(card(b).locator("strong")).toHaveText("Shopping");
  await expect(card(b)).toContainText("1 of 3");
  await expect(card(b)).not.toContainText("edited");

  await card(b).getByText("eggs!").click();
  await shown(a).toBe("*milk, *eggs!, bread, dark");
  await a.getByRole("button", { name: "Add item" }).click();
  await expect(field(a)).toBeFocused();
  await a.keyboard.type("tea");
  await title(a).click();
  // Under the last item, on a phone there is a lot of room.
  const { x, y, width, height } = (await a.getByRole("dialog").boundingBox())!;
  await a.mouse.click(x + width / 2, y + height - 12);
  await a.keyboard.type("!");
  await a.keyboard.press("Escape");
  await shown(b).toBe("*milk, *eggs!, bread, dark, tea!");
});

test("a list is pasted with its marks, moved by the handle and cleaned up", async ({ server, browser }) => {
  const a = await server.device(browser);
  await open(a);
  await a.keyboard.type("first");
  await a.keyboard.press("Enter");
  await field(a).evaluate((el) => {
    const clipboardData = new DataTransfer();
    clipboardData.setData("text/plain", "- [x] milk\n- [ ] bread\n\n* eggs\n");
    el.dispatchEvent(new ClipboardEvent("paste", { clipboardData, bubbles: true, cancelable: true }));
  });
  await typed(a).toBe("first, *milk, bread, , eggs");
  const line = a.locator(".line").last();
  const from = (await line.locator(".handle").boundingBox())!;
  const to = (await a.locator(".line").first().boundingBox())!;
  await a.mouse.move(from.x + 20, from.y + 10);
  await a.mouse.down();
  await a.mouse.move(from.x + 20, to.y + 5, { steps: 8 });
  await a.mouse.up();
  await typed(a).toBe("eggs, first, *milk, bread, ");
  await a.getByRole("button", { name: "Done" }).click();
  await shown(a).toBe("eggs, first, *milk, bread");
  await card(a).getByText("bread").click({ button: "right" });
  await a.getByRole("menuitem", { name: "Delete ticked items" }).click();
  await a.getByRole("button", { name: "Delete", exact: true }).click();
  await shown(a).toBe("eggs, first, bread");
  // Nothing written, nothing sent.
  await open(a);
  await a.getByRole("button", { name: "Done" }).click();
  await expect(a.getByRole("dialog")).toHaveCount(0);
  await expect(a.locator("article")).toHaveCount(1);
  // The last note is changed with the arrow, like any other.
  await a.getByLabel("Note", { exact: true }).press("ArrowUp");
  await expect(field(a)).toBeVisible();
});

test("two devices change a checklist at once, and one of them is offline", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  await create(a, "Trip", "tent", "map", "soap");
  await shown(b).toBe("tent, map, soap");
  await b.context().setOffline(true);
  await card(b).getByText("map").click();
  await b.getByRole("button", { name: "Add item" }).click();
  await b.keyboard.type("water");
  await b.getByRole("button", { name: "Done" }).click();
  await shown(b).toBe("tent, *map, soap, water");

  // Open on the other device, with the cursor in the middle of a word.
  await a.getByRole("button", { name: "Add item" }).click();
  await a.keyboard.type("knfe");
  await a.keyboard.press("ArrowLeft");
  await a.keyboard.press("ArrowLeft");
  await a.getByRole("dialog").getByRole("checkbox", { name: "tent" }).click(); // the cursor stays
  await b.context().setOffline(false);
  // Both have added something in the same place, so either can be first.
  await typed(a).toMatch(/^\*tent, \*map, soap, (knfe, water|water, knfe)$/);
  await a.keyboard.type("i");
  await typed(a).toMatch(/knife/);
  await a.getByRole("button", { name: "Done" }).click();
  for (const p of [a, b]) await shown(p).toMatch(/^\*tent, \*map, soap, (knife, water|water, knife)$/);
  expect(await card(a).locator("ul").innerText()).toBe(await card(b).locator("ul").innerText());
});

test("an app from before can edit a checklist and doesn't destroy it", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Trip", "tent", "map");
  const { call, notes } = await server.client();
  const [m] = (await call("GET", "/api/messages")).messages;
  const { body } = notes.open(m.id, m.data);
  expect(body).toBe("Trip\n- [ ] tent\n- [ ] map");
  await card(a).getByText("map").click();
  await expect.poll(async () => notes.open(m.id, (await call("GET", "/api/messages")).messages[0].data).body).toContain("[x] map");
  await call("PATCH", `/api/messages/${m.id}`, { data: notes.seal(m.id, { body: "Trip\n- [ ] tent\ncall Eva\n- [x] map", files: [], preview: null }) });
  await shown(a).toBe("tent, call Eva, *map");
  await card(a).getByText("tent").click();
  await shown(a).toBe("*tent, call Eva, *map");
  await menu(a, "Edit");
  await typed(a).toBe("*tent, call Eva, *map");
});

/* ---------- Links ---------- */

async function link(p: Page, name: string) {
  await menu(p, "Public link");
  const section = p.getByRole("region", { name });
  await section.getByRole("button", { name: "Create link" }).click();
  const url = await section.getByRole("textbox", { name }).inputValue();
  await p.getByRole("button", { name: "Close" }).click();
  return url;
}
/** Somebody without an account. */
async function visit(browser: Browser, url: string) {
  const p = await (await browser.newContext()).newPage();
  await p.goto(url);
  return p;
}
const LOOK = "Read-only link";
const CHANGE = "Link that can change it";

test("a link of a kind that only newer apps know can be revoked, and the copy of any note stays up to date", async ({ server, browser }) => {
  const a = await server.device(browser, { serviceWorkers: "block" });
  const field = a.getByRole("textbox", { name: "Note" });
  await field.fill("only a text");
  await field.press("Enter");
  const { call } = await server.client();
  await expect.poll(async () => (await call("GET", "/api/messages")).messages.length).toBe(1);
  const [m] = (await call("GET", "/api/messages")).messages;
  const { read } = await call("PUT", `/api/links/${m.id}/read`, { kind: "note", data: "old", seq: m.seq });
  await a.locator("article").last().getByText("only a text").click({ button: "right" });
  await a.getByRole("menuitem", { name: "Edit", exact: true }).click();
  await field.fill("another text");
  await field.press("Enter");
  await expect.poll(async () => (await call("GET", `/api/links/${m.id}`)).seq).toBeGreaterThan(m.seq);
  expect((await call("GET", `/api/links/${m.id}`)).data).not.toBe("old");

  await a.route("**/api/links", async (r) => r.fulfill({ json: (await (await r.fetch()).json()).map((l: object) => ({ ...l, kind: "several", more: [] })) }));
  await a.getByRole("button", { name: "Settings" }).click();
  await a.getByRole("button", { name: "Public links" }).click();
  await a.getByRole("button", { name: "Revoke the link to something from a newer version" }).click();
  await a.getByRole("button", { name: "Revoke", exact: true }).click();
  await expect(a.getByText("There are no public links")).toBeVisible();
  expect((await fetch(`${server.url}/api/shared/${read}`)).status).toBe(404);
});

test("the page of a public link always comes from the server", async ({ server, browser }) => {
  const a = await server.device(browser);
  await expect.poll(() => a.evaluate(() => !!navigator.serviceWorker.controller)).toBe(true);
  expect((await a.goto(server.url))!.fromServiceWorker()).toBe(true);
  expect((await a.goto(`${server.url}/s/${"0".repeat(32)}`))!.fromServiceWorker()).toBe(false);
  await expect(a.getByRole("alert")).toBeVisible();
});

test("a checklist is shared to look at and to change @phone", async ({ server, browser }) => {
  await server.pay();
  const a = await server.device(browser);
  await create(a, "Party", "cake", "candles");
  const [look, change] = [await link(a, LOOK), await link(a, CHANGE)];
  const [reader, guest, other] = [await visit(browser, look), await visit(browser, change), await visit(browser, change)];
  const page = (p: Page) => p.locator(".list");
  await shown(reader, page(reader)).toBe("cake, candles");
  await expect(reader).toHaveTitle("Party");
  await expect(reader.getByRole("checkbox", { name: "cake" })).toBeDisabled();
  await expect(field(reader)).toHaveCount(0);

  // The owner, two guests and a reader see the same.
  await guest.getByRole("checkbox", { name: "cake" }).click();
  await other.getByRole("button", { name: "Add item" }).click();
  await other.keyboard.type("balloons");
  await a.getByRole("button", { name: "Add item" }).click();
  await a.keyboard.type("music");
  const all = (order: string[]) => order.sort().join(", ");
  const same = ["*cake", "candles", "balloons", "music"].sort().join(", ");
  for (const p of [guest, other, a])
    await expect.poll(() => p.locator(".line").evaluateAll((l) => l.map((x) => (x.querySelector("input")!.checked ? "*" : "") + x.querySelector("span")!.textContent)).then(all)).toBe(same);
  await expect.poll(async () => all((await page(reader).locator("li").evaluateAll((l) => l.map((x) => (x.querySelector("input")!.checked ? "*" : "") + x.textContent!.trim()))))).toBe(same);
  await a.getByRole("button", { name: "Done" }).click();
  await expect(card(a)).toContainText("1 of 4");

  // Whoever can only look can't write, whatever they send.
  const token = new URL(look).pathname.split("/")[2];
  const copy = await (await fetch(`${server.url}/api/shared/${token}`)).json();
  expect((await fetch(`${server.url}/api/shared/${token}`, { method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(copy) })).status).toBe(403);

  // Revoking one of them, with something unsaved on the page.
  await guest.context().setOffline(true);
  await guest.getByRole("checkbox", { name: "candles" }).click();
  await expect(guest.getByRole("status")).toContainText("Not saved yet");
  await menu(a, "Public link");
  await a.getByRole("region", { name: CHANGE }).getByRole("button", { name: "Revoke" }).click();
  await a.getByRole("button", { name: "Revoke", exact: true }).last().click();
  await expect(a.getByRole("region", { name: CHANGE }).getByRole("button", { name: "Create link" })).toBeVisible();
  await expect(other.getByRole("alert")).toContainText("This link doesn't work");
  await guest.context().setOffline(false);
  await expect(guest.getByRole("alert")).toContainText("your last changes weren't saved");
  await expect(guest.locator(".list")).toContainText("balloons");
  await a.getByRole("button", { name: "Close" }).click();
  await card(a).getByText("music").click();
  await expect(reader.getByRole("checkbox", { name: "music" })).toBeChecked();
  await expect(reader.getByRole("checkbox", { name: "candles" })).not.toBeChecked();

  // They are in the settings too, and go away with the note.
  await a.getByRole("button", { name: "Settings" }).click();
  await a.getByRole("button", { name: "Public links" }).click();
  await expect(a.getByRole("listitem").filter({ hasText: "Party" })).toContainText("Read-only");
  await a.keyboard.press("Escape");
  await menu(a, "Delete");
  await a.getByRole("button", { name: "Delete", exact: true }).click();
  await expect(reader.getByRole("alert")).toContainText("This link doesn't work");
});

test("a guest without a connection can delete what somebody else has just added", async ({ server, browser }) => {
  await server.pay();
  const a = await server.device(browser);
  await create(a, "Party", "cake", "candles");
  const change = await link(a, CHANGE);
  const [guest, other] = [await visit(browser, change), await visit(browser, change)];
  // Only what the guest sends is lost. What the others do still comes in.
  let lost = true;
  await guest.route("**/api/shared/**", (r) => (lost && r.request().method() === "PUT" ? r.abort() : r.continue()));
  await guest.getByRole("checkbox", { name: "cake" }).click();
  await expect(guest.getByRole("status")).toContainText("Not saved yet");
  await other.getByRole("button", { name: "Add item" }).click();
  await other.keyboard.type("balloons");
  await typed(guest).toBe("*cake, candles, balloons");
  await field(guest).fill("cake\ncandles");
  await typed(guest).toBe("*cake, candles");
  lost = false;
  await typed(other).toBe("*cake, candles");
  await typed(guest).toBe("*cake, candles");
});

test("what guests change while every device is away comes in later", async ({ server, browser }) => {
  await server.pay();
  const a = await server.device(browser);
  await create(a, "Party", "cake", "candles");
  const change = await link(a, CHANGE);
  await a.context().setOffline(true);
  await card(a).getByText("candles").click();
  const [guest, other] = [await visit(browser, change), await visit(browser, change)];
  await guest.getByRole("checkbox", { name: "cake" }).click();
  await expect(other.getByRole("checkbox", { name: "cake" })).toBeChecked();
  await field(other).evaluate((el: HTMLTextAreaElement) => (el.focus(), el.setSelectionRange(0, 4)));
  await other.keyboard.type("big cake");
  await typed(guest).toBe("*big cake, candles");
  await a.context().setOffline(false);
  await shown(a).toBe("*big cake, *candles");
  await typed(guest).toBe("*big cake, *candles");
  // Nothing but a checklist gets into the note.
  const token = new URL(change).pathname.split("/")[2];
  const { version } = await (await fetch(`${server.url}/api/shared/${token}`)).json();
  const put = (data: string, version: number) => fetch(`${server.url}/api/shared/${token}`, { method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ data, version }) });
  expect((await put("nonsense", version)).status).toBe(200);
  await expect.poll(async () => (await (await fetch(`${server.url}/api/shared/${token}`)).json()).data).not.toBe("nonsense");
  await typed(await visit(browser, change)).toBe("*big cake, *candles");
  await shown(a).toBe("*big cake, *candles");
});

test("the free plan has links to look, the other ones need Plus", async ({ server, browser }) => {
  test.skip(!CLOUD, "only the cloud has plans");
  const a = await server.device(browser);
  await create(a, "Party", "cake");
  const reader = await visit(browser, await link(a, LOOK));
  await shown(reader, reader.locator(".list")).toBe("cake");
  await menu(a, "Public link");
  await a.getByRole("region", { name: CHANGE }).getByRole("button", { name: "Create link" }).click();
  await expect(a.getByRole("dialog")).toContainText("nobody buys the milk twice");
  await a.keyboard.press("Escape");

  await server.pay();
  await expect.poll(() => a.evaluate(() => fetch("/api/me").then((r) => r.json()).then((m) => m.plan))).toBe("plus");
  const guest = await visit(browser, await link(a, CHANGE));
  await guest.getByRole("checkbox", { name: "cake" }).click();
  await shown(a).toBe("*cake");
  // When the plan ends, the link still shows it.
  await server.pay("free");
  await expect(field(guest)).toHaveCount(0);
  await card(a).getByText("cake").click();
  await expect(guest.getByRole("checkbox", { name: "cake" })).not.toBeChecked();
});
