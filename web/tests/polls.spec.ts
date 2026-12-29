import { expect, type Browser, type Page } from "@playwright/test";
import { readable } from "../src/lib/geo";
import { formatPoll, parsePoll, shuffled, tally, valid } from "../src/lib/poll";
import { test } from "./server";

const BODY = "Where to eat?\n○ Pizza\n○ Sushi\n#poll names=all revote";

/** The same cases are in the Android tests. */
const VOTES: [what: string, multiple: boolean, options: number[], ballots: unknown[], counts: number[], voters: number][] = [
  ["one vote each", false, [0, 1], [[0], [1], [1]], [1, 2], 3],
  ["nobody", false, [0, 1], [], [0, 0], 0],
  ["only the first choice counts", false, [0, 1], [[1, 0]], [0, 1], 1],
  ["several choices", true, [0, 1, 2], [[0, 2], [2]], [1, 0, 2], 2],
  ["the same choice twice", true, [0, 1], [[1, 1, 1]], [0, 1], 1],
  ["deleted options", false, [1, 2], [[0], [0, 2], [1]], [1, 1], 2],
  ["nonsense", true, [0, 1], [null, "0", { 0: 1 }, ["0"], [0.5], [-1], [7], [[0]]], [0, 0], 0],
];

test("votes are counted, also when somebody sends nonsense", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  for (const [what, multiple, options, ballots, counts, voters] of VOTES) {
    const t = tally(options, ballots.map((choices) => ({ choices })), multiple);
    expect([options.map((o) => t.by.get(o)!.length), t.voters], what).toEqual([counts, voters]);
  }
  expect(valid([2, 0], [0, 1], false)).toEqual([0]);
  const options = [...Array(6).keys()].map((id) => ({ id }));
  const orders = [...Array(40).keys()].map((i) => shuffled(options, `voter ${i}`).map((o) => o.id));
  expect(shuffled(options, "voter 0").map((o) => o.id)).toEqual(orders[0]);
  expect(new Set(orders.map(String)).size).toBeGreaterThan(30);
  // Every option gets to be the first one for somebody.
  expect(new Set(orders.map((o) => o[0])).size).toBe(6);
});

test("a poll is a note that other apps can read", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  const poll = { question: "Where to eat?", options: ["Pizza", "Sushi"], names: "all", multiple: false, adding: false, revote: true, shuffle: false, right: null, until: null } as const;
  expect(parsePoll(BODY)).toEqual(poll);
  expect(formatPoll({ ...poll, options: [...poll.options] })).toBe(BODY);
  expect(readable(BODY)).toBe("Where to eat?\n○ Pizza\n○ Sushi");
  const all = "a\n○ b\n#poll names=none multiple add revote shuffle right=0 until=1767117600000";
  expect(formatPoll(parsePoll(all)!)).toBe(all);
  expect(parsePoll(formatPoll({ ...poll, question: " a\nb ", options: ["c\n#poll", "d"] }))).toMatchObject({ question: "a b", options: ["c #poll", "d"] });
  for (const other of ["", "a", "a\n○ b", "a\n#poll names=all", "a\n○ b\n#poll names=some", "a\nb\n#poll names=all", "\n○ b\n#poll names=all", "a\n○ b\n#poll names=all right=1", `${BODY}\n`]) expect(parsePoll(other), other).toBeNull();
});

/* ---------- In the app ---------- */

const card = (p: Page) => p.locator("article").last();
const sharing = (p: Page) => p.getByRole("dialog", { name: "Public links" });
const option = (p: Page, name: string) => p.getByRole("radio", { name }).or(p.getByRole("checkbox", { name }));
const button = (p: Page, name: string) => p.getByRole("button", { name, exact: true });

async function create(p: Page, question: string, options: string[], switches: string[] = [], more = async () => {}) {
  await button(p, "Add").click();
  await p.getByRole("menuitem", { name: "Poll" }).click();
  await expect(p.getByLabel("Question")).toBeFocused();
  await p.keyboard.type([question, ...options].join("\n"));
  for (const s of switches) await p.getByRole("switch", { name: s }).click();
  await more();
  await button(p, "Create").click();
  await expect(sharing(p).getByRole("button", { name: "Create link" })).toHaveCount(2);
}
/** Makes both links. */
async function links(p: Page) {
  const get = async (title: string) => {
    const part = sharing(p).getByRole("region", { name: title });
    await part.getByRole("button", { name: "Create link" }).click();
    return part.getByRole("textbox").inputValue();
  };
  const both = { write: await get("Link to vote"), read: await get("Read-only link") };
  await button(p, "Close").click();
  return both;
}
async function visit(browser: Browser, link: string) {
  const p = await (await browser.newContext()).newPage();
  await p.goto(link);
  return p;
}
async function vote(p: Page, choice: string, name?: string) {
  await option(p, choice).check();
  await button(p, "Vote").click();
  if (name === undefined) return;
  await p.getByRole("textbox", { name: "Your name" }).fill(name);
  await p.getByRole("dialog").getByRole("button", { name: "Vote" }).click();
}
/** "50% Pizza 1 Ann" for each option. */
const results = (p: Page) => expect.poll(async () => (await p.locator("li:has(.result)").allInnerTexts()).map((t) => t.replace(/\s+/g, " ").trim()));

test("people vote with a link and everybody sees it @phone", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Where to eat?", ["Pizza", "Sushi"]);
  const { write, read } = await links(a);
  const b = await server.device(browser);
  const [ann, bob, reader] = [await visit(browser, write), await visit(browser, write), await visit(browser, read)];
  await expect(ann).toHaveTitle("Where to eat?");
  await results(reader).toEqual(["0% Pizza 0", "0% Sushi 0"]);
  await expect(option(reader, "Pizza")).toHaveCount(0);

  await expect(button(ann, "Vote")).toBeDisabled();
  await option(ann, "Pizza").check();
  await button(ann, "Vote").click();
  // Nobody votes without a name.
  await ann.getByRole("dialog").getByRole("button", { name: "Vote" }).click();
  await expect(ann.getByRole("textbox", { name: "Your name" })).toBeFocused();
  await ann.getByRole("textbox", { name: "Your name" }).fill("Ann");
  await ann.keyboard.press("Enter");
  await results(ann).toEqual(["100% Pizza Your vote 1 Ann", "0% Sushi 0"]);
  for (const p of [reader, a, b]) await results(p).toEqual(["100% Pizza 1 Ann", "0% Sushi 0"]);
  // Whoever hasn't voted only sees how many have.
  await expect(bob.getByRole("status")).toHaveText("1 vote");
  await expect(bob.getByText("Ann")).toHaveCount(0);
  await vote(bob, "Sushi", "Bob");
  await results(bob).toEqual(["50% Pizza 1 Ann", "50% Sushi Your vote 1 Bob"]);
  await results(ann).toEqual(["50% Pizza Your vote 1 Ann", "50% Sushi 1 Bob"]);

  // The browser knows the vote after a reload, and changes it instead of adding one.
  await ann.reload();
  await results(ann).toEqual(["50% Pizza Your vote 1 Ann", "50% Sushi 1 Bob"]);
  await button(ann, "Change vote").click();
  await option(ann, "Sushi").check();
  await button(ann, "Vote").click();
  await expect(ann.getByRole("textbox", { name: "Your name" })).toHaveValue("Ann");
  await ann.keyboard.press("Enter");
  for (const p of [reader, b]) await results(p).toEqual(["0% Pizza 0", "100% Sushi 2 Ann, Bob"]);

  // The account votes in the app.
  await button(a, "Vote").click();
  await option(a, "Pizza").check();
  await button(a, "Vote").click();
  await a.getByRole("textbox", { name: "Your name" }).fill("Me");
  await a.keyboard.press("Enter");
  await results(a).toEqual(["33% Pizza Your vote 1 Me", "67% Sushi 2 Ann, Bob"]);
  await results(reader).toEqual(["33% Pizza 1 Me", "67% Sushi 2 Ann, Bob"]);

  // Without the link to vote the results stay.
  await a.getByText("Where to eat?").click({ button: "right" });
  await expect(a.getByRole("menuitem", { name: "Edit" })).toHaveCount(0);
  await a.getByRole("menuitem", { name: "Public link" }).click();
  await sharing(a).getByRole("region", { name: "Link to vote" }).getByRole("button", { name: "Revoke" }).click();
  await a.getByRole("alertdialog").getByRole("button", { name: "Revoke" }).click();
  await expect(ann.getByRole("alert")).toContainText("doesn't work");
  await results(reader).toEqual(["33% Pizza 1 Me", "67% Sushi 2 Ann, Bob"]);
});

test("anonymous, several answers, own options and another order for each voter", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Toppings", ["Ham", "Olives", "Corn"], ["Anonymous voting", "Allow multiple answers", "Allow adding options", "Shuffle options"], () => expect(a.getByRole("switch", { name: "Show who voted" })).toBeDisabled());
  const { write, read } = await links(a);
  const [ann, reader] = [await visit(browser, write), await visit(browser, read)];
  await expect(ann.getByText("Anonymous · Choose one or more")).toBeVisible();
  await button(ann, "Add an option").click();
  await ann.keyboard.type("Pineapple");
  await ann.keyboard.press("Enter");
  await expect(option(ann, "Pineapple")).toBeChecked();
  await vote(ann, "Corn");
  await results(reader).toEqual(["0% Ham 0", "0% Olives 0", "100% Corn 1", "100% Pineapple 1"]);
  await expect(ann.getByRole("dialog")).toHaveCount(0);
  await expect(card(a).getByText("Pineapple")).toBeVisible();
  // Everybody has their own order, and keeps it.
  const order = (p: Page) => p.locator("li").allInnerTexts().then((all) => all.map((t) => /Ham|Olives|Corn|Pineapple/.exec(t)![0]).join());
  const before = await order(ann);
  await ann.reload();
  await results(ann).toHaveLength(4);
  expect(await order(ann)).toBe(before);
});

test("names that only the author sees, and a correct answer", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Capital of Australia?", ["Sydney", "Canberra"], ["Show who voted", "Set correct answer"], async () => {
    for (const s of ["Allow multiple answers", "Allow adding options", "Allow revoting"]) await expect(a.getByRole("switch", { name: s })).toBeDisabled();
    await a.getByRole("radio", { name: "Option 2 is correct" }).check();
  });
  const { write, read } = await links(a);
  const [ann, reader] = [await visit(browser, write), await visit(browser, read)];
  const [first] = await Promise.all([ann.waitForResponse((r) => /\/api\/shared\/\w+\?/.test(r.url())), ann.reload()]);
  await expect(ann.getByText("Only the author sees the names")).toBeVisible();
  expect((await first.json()).poll.answer).toBeNull();
  await vote(ann, "Sydney", "Ann");
  await results(ann).toEqual(["100% Sydney Your vote 1", "0% Canberra 0"]);
  await expect(ann.getByRole("img", { name: "Correct answer" })).toBeVisible();
  await expect(ann.getByRole("img", { name: "Your vote, wrong" })).toBeVisible();
  await expect(button(ann, "Change vote")).toHaveCount(0);
  await results(reader).toEqual(["100% Sydney 1", "0% Canberra 0"]);
  await results(a).toEqual(["100% Sydney 1 Ann", "0% Canberra 0"]);
});

test("the correct answer can't be an empty option", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Capital of Italy?", ["Milan", "Turin", "Rome"], ["Set correct answer"], async () => {
    const right = (n: number) => a.getByRole("radio", { name: `Option ${n} is correct` });
    await right(3).check();
    await a.getByLabel("Option 3", { exact: true }).fill("");
    await expect(right(3)).not.toBeChecked();
    await button(a, "Create").click();
    await expect(a.getByRole("dialog", { name: "New poll" })).toBeVisible();
    await a.getByLabel("Option 3", { exact: true }).fill("Rome");
    await expect(right(3)).toBeChecked();
    await a.getByLabel("Option 3", { exact: true }).fill("");
    await a.getByLabel("Option 2", { exact: true }).fill("Rome");
    await right(2).check();
  });
  await button(a, "Close").click();
  await expect(card(a).getByRole("button", { name: "Vote" })).toBeVisible();
  await expect(card(a)).not.toContainText("#poll");
});

test("everybody gets the option they have added, also at the same time", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Toppings", ["Ham", "Olives"], ["Allow multiple answers", "Allow adding options"]);
  const { write } = await links(a);
  const [ann, ben] = [await visit(browser, write), await visit(browser, write)];
  const add = async (p: Page, text: string) => {
    await button(p, "Add an option").click();
    await p.keyboard.type(text);
    await p.keyboard.press("Enter");
  };
  // Ben's option reaches Ann before the answer to her own.
  await ann.route("**/api/shared/**", async (r) => {
    if (r.request().method() !== "POST") return r.continue();
    const answer = await r.fetch();
    await add(ben, "Pineapple");
    await expect(option(ann, "Pineapple")).toBeVisible();
    await r.fulfill({ response: answer });
  });
  await add(ann, "Corn");
  await expect(option(ann, "Corn")).toBeChecked();
  await expect(option(ann, "Pineapple")).not.toBeChecked();
});

test("a selected poll is copied the way people read it", async ({ server, browser, browserName }) => {
  test.skip(browserName !== "chromium", "only Chromium lets a test read the clipboard");
  const a = await server.device(browser, { permissions: ["clipboard-read", "clipboard-write"] });
  await create(a, "Where to eat?", ["Pizza", "Sushi"]);
  await button(a, "Close").click();
  await card(a).getByText("Where to eat?").click({ button: "right" });
  await a.getByRole("menuitem", { name: "Select" }).click();
  await button(a, "Copy text").click();
  await expect.poll(() => a.evaluate(() => navigator.clipboard.readText())).toBe("Where to eat?\n○ Pizza\n○ Sushi");
});

test("options can be deleted, and their votes with them", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "When?", ["Monday", "Tuesday", "Friday"], ["Allow revoting"]);
  const { write } = await links(a);
  const [ann, bob, late] = [await visit(browser, write), await visit(browser, write), await visit(browser, write)];
  await vote(ann, "Monday", "Ann");
  await vote(bob, "Friday", "Bob");
  await results(a).toEqual(["50% Monday 1 Ann", "0% Tuesday 0", "50% Friday 1 Bob"]);
  await expect(button(ann, "Change vote")).toHaveCount(0);
  await option(late, "Monday").check();
  await a.getByText("When?").click({ button: "right" });
  await a.getByRole("menuitem", { name: "Delete options" }).click();
  await button(a, "Delete Monday").click();
  await expect(a.getByRole("alertdialog")).toContainText('Delete "Monday" and its vote? Whoever voted only for it can vote again.');
  await a.getByRole("alertdialog").getByRole("button", { name: "Delete" }).click();
  await results(a).toEqual(["0% Tuesday 0", "100% Friday 1 Bob"]);
  await button(a, "Delete Tuesday").click();
  await a.getByRole("alertdialog").getByRole("button", { name: "Delete" }).click();
  await results(a).toEqual(["100% Friday 1 Bob"]);
  await expect(button(a, "Delete Friday")).toBeDisabled();
  await button(a, "Done").click();
  await results(bob).toEqual(["100% Friday Your vote 1 Bob"]);
  // Ann votes again, although votes can't be changed.
  await expect(option(ann, "Monday")).toHaveCount(0);
  await expect(button(late, "Vote")).toBeDisabled();
  await vote(ann, "Friday", "Ann");
  await results(ann).toEqual(["100% Friday Your vote 2 Bob, Ann"]);
});

test("a poll ends, and what was missed offline comes in", async ({ server, browser }) => {
  const a = await server.device(browser);
  const { call, notes } = await server.client();
  const id = crypto.randomUUID();
  const data = notes.seal(id, { body: BODY.replace("revote", `revote until=${Date.now() + 9000}`), files: [] });
  await call("PUT", "/api/messages", { messages: [{ id, data }] });
  await a.getByText("Where to eat?").click({ button: "right" });
  await a.getByRole("menuitem", { name: "Public link" }).click();
  await expect(sharing(a).getByRole("button", { name: "Create link" })).toHaveCount(2);
  const { write, read } = await links(a);
  const [ann, bob, reader] = [await visit(browser, write), await visit(browser, write), await visit(browser, read)];
  await results(reader).toHaveLength(2);
  await a.context().setOffline(true);
  await vote(ann, "Pizza", "Ann");
  await results(reader).toEqual(["100% Pizza 1 Ann", "0% Sushi 0"]);
  await a.context().setOffline(false);
  await results(a).toEqual(["100% Pizza 1 Ann", "0% Sushi 0"]);
  await expect(button(bob, "Vote")).toBeVisible();
  await expect(bob.getByText(/^Ended/)).toBeVisible({ timeout: 15_000 });
  await results(bob).toEqual(["100% Pizza 1 Ann", "0% Sushi 0"]);
  await expect(button(ann, "Change vote")).toHaveCount(0);
  await expect(a.getByText(/^Ended/)).toBeVisible();
});

test("a poll is on the list of links, and gone with the note", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Where to eat?", ["Pizza", "Sushi"]);
  const { write } = await links(a);
  const ann = await visit(browser, write);
  await expect(option(ann, "Pizza")).toBeVisible();
  await button(a, "Settings").click();
  await a.getByRole("dialog").getByRole("button", { name: "Public links" }).click();
  await expect(a.getByText("Where to eat?Can vote.")).toBeVisible();
  await expect(a.getByText("Where to eat?Read-only.")).toBeVisible();
  await a.keyboard.press("Escape");
  await a.locator("article .question").click({ button: "right" });
  await a.getByRole("menuitem", { name: "Delete", exact: true }).click();
  await a.getByRole("alertdialog").getByRole("button", { name: "Delete" }).click();
  await expect(ann.getByRole("alert")).toContainText("doesn't work");
});
