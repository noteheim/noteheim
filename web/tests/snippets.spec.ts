import { expect, type Browser, type Page } from "@playwright/test";
import { readable, written } from "../src/lib/geo";
import { merge, parseList } from "../src/lib/list";
import { fileName, fitsLink, formatSnippet, mergeText, parseSnippet, toSnippet } from "../src/lib/snippet";
import type { Op } from "../src/lib/types";
import { addTable, changes, eraseCell, indent, link, mark, newline, prefix, type Change } from "../src/lib/typing";
import { test } from "./server";

/** Every letter is a line. The same cases are in the Android tests. */
const CASES: [what: string, base: string, mine: string, theirs: string, result: string][] = [
  ["two places", "abcde", "aXcde", "abcYe", "aXcYe"],
  ["the start and the end", "abc", "Xabc", "abcY", "XabcY"],
  ["two lines under each other", "abc", "Xbc", "aYc", "XYc"],
  ["the same line", "abc", "aXc", "aYc", "aYXc"],
  ["the same change", "abc", "aXc", "aXc", "aXc"],
  ["the same change and another one", "abcd", "aXcd", "aXcY", "aXcY"],
  ["both at the end", "ab", "abX", "abY", "abYX"],
  ["a deletion and a change somewhere else", "abcde", "acde", "abcdY", "acdY"],
  ["a deletion and a change of the same line", "abc", "ac", "aXc", "aXc"],
  ["everything deleted", "abc", "", "abc", ""],
  ["everything written again", "abc", "XYZ", "abcd", "abcdXYZ"],
  ["lines that come again", "aabaa", "aabaaX", "Yaabaa", "YaabaaX"],
];

test.describe("without a browser", () => {
  test.skip(({ browserName }) => browserName !== "chromium", "once is enough");

  test("changes of a text are merged by lines", () => {
    const text = (letters: string) => [...letters].join("\n");
    for (const [what, base, mine, theirs, result] of CASES) {
      const [b, m, t, r] = [base, mine, theirs, result].map(text);
      expect(mergeText(b, m, t), what).toBe(r);
      // The answer of the server got lost, and the same change is sent again.
      expect(mergeText(b, m, r), `${what}, repeated`).toBe(r);
    }
  });

  test("whatever is written at once, nothing gets lost", () => {
    let seed = 7;
    const random = (n: number) => (seed = (seed * 48271) % 2147483647) % n;
    let added = 0;
    const change = (text: string) => {
      const lines = text.split("\n");
      const at = random(lines.length);
      if (random(3)) lines.splice(at, random(2), `new ${++added}`, ...(random(3) ? [] : [""]));
      else lines.splice(at, 1 + random(2));
      return lines.join("\n");
    };
    let twice = 0;
    for (let round = 0; round < 5000; round++) {
      const base = Array.from({ length: 1 + random(12) }, () => ["", "a", "b", "c", "d"][random(5)]).join("\n");
      let [mine, theirs] = [base, base];
      for (let i = random(4); i >= 0; i--) mine = change(mine);
      for (let i = random(4); i >= 0; i--) theirs = change(theirs);
      const both = mergeText(base, mine, theirs);
      // An open field gets only what is different.
      expect(changes(mine, both).reduceRight((text, c) => text.slice(0, c.from) + c.insert + text.slice(c.to), mine)).toBe(both);
      for (const l of `${mine}\n${theirs}`.split("\n").filter((l) => l.startsWith("new"))) expect(both.split("\n").filter((x) => x === l), `${l} of ${JSON.stringify([base, mine, theirs, both])}`).toHaveLength(1);
      const again = mergeText(base, mine, both).split("\n").filter((l) => l.startsWith("new"));
      if (new Set(again).size !== again.length) twice++;
    }
    // Only when the answer of the server gets lost after both have changed the same place, and the lines around it are the same.
    expect(twice).toBeLessThan(100);
  });

  test("a long text is merged quickly", () => {
    const lines = Array.from({ length: 20_000 }, (_, i) => `line ${i} ${"x".repeat(i % 40)}`);
    const start = performance.now();
    expect(mergeText(lines.join("\n"), lines.with(10, "mine").join("\n"), lines.with(19_000, "theirs").join("\n"))).toBe(lines.with(10, "mine").with(19_000, "theirs").join("\n"));
    const other = lines.map((l) => `${l}!`);
    mergeText(lines.join("\n"), other.join("\n"), lines.with(5, "theirs").join("\n"));
    expect(performance.now() - start).toBeLessThan(1500);
  });

  test("a snippet is a note that other apps can read", () => {
    for (const body of ["# Title\n\ntext", "#\n\ntext", "#\n\n", "# a # b\n\n\n\n- [ ] x\n"]) expect(formatSnippet(parseSnippet(body)!), body).toBe(body);
    expect(parseSnippet("# Title\n\na\nb")).toEqual({ title: "Title", text: "a\nb" });
    expect(formatSnippet({ title: " two\nlines ", text: "" })).toBe("# two lines\n\n");
    for (const other of ["", "text", "# Title", "# Title\ntext", "## Title\n\ntext", "#tag\n\ntext", "\n# Title\n\ntext"]) expect(parseSnippet(other), other).toBeNull();
    // It isn't a checklist, no matter how many tasks are in it.
    expect(parseList("# Title\n\n- [ ] a\n- [x] b")).toBeNull();
    expect(parseList("Title\n- [ ] a\n- [x] b")).not.toBeNull();
    expect(readable("# Title\n\n## Some **bold** `text`\n- [ ] a_b * c")).toBe("Title\nSome bold text\na_b * c");
    expect(readable("# Title\n\nan *old* [map](https://a.b/c_d), _very_ **_nice_**")).toBe("Title\nan old map, very nice");
    // Titles never end up in two lines, because then it wouldn't be a snippet anymore.
    expect(merge("# a\n\nx\ny", "# b\n\nx\ny", "# c\n\nx\nz")).toBe("# b\n\nx\nz");
    expect(merge("one\n\ntwo\n\nthree", "# one\n\ntwo\n\nthree", "one\n\ntwo\n\n3")).toBe("# one\n\ntwo\n\n3");
    const op = { kind: "edit", quiet: true, id: "a", base: "# a\n\nx\n\ny", body: "# a\n\nX\n\ny" } as Op;
    expect(written("# a\n\nx\n\nY", op)).toBe("# a\n\nX\n\nY");
  });

  test("a longer note becomes a snippet", () => {
    const cases: [string, string, string][] = [
      ["Plan\n\n1. a\n2. b", "Plan", "1. a\n2. b"],
      ["## Plan\n1. a", "Plan", "1. a"],
      ["Plan\n \n  - a\n  - b", "Plan", "  - a\n  - b"],
      ["one\ntwo\nthree\nfour", "", "one\ntwo\nthree\nfour"],
      ["- a\n\n- b", "", "- a\n\n- b"],
      ["", "", ""],
      [`${"long ".repeat(30)}\n\nend`, "", `${"long ".repeat(30)}\n\nend`],
    ];
    for (const [body, title, text] of cases) expect(toSnippet(body), body).toEqual({ title, text });
    expect(fileName(" a/b: c? ")).toBe("a b c.md");
    expect(fileName("..")).toBe("...md");
    expect(fileName("")).toBe("Snippet.md");
    expect(fitsLink("a".repeat(380_000))).toBe(true);
    expect(fitsLink("č".repeat(200_000))).toBe(false);
  });

  /** "|" is the cursor, or both ends of the selection. */
  test("keys and buttons change the text", () => {
    const run = (before: string, change: (all: string, from: number, to: number) => Change | null, sign = "|") => {
      const from = before.indexOf(sign);
      const all = before.replaceAll(sign, "");
      const c = change(all, from, before.lastIndexOf(sign) > from ? before.lastIndexOf(sign) - 1 : from);
      if (!c) return null;
      const now = all.slice(0, c.from) + c.text + all.slice(c.to);
      return now.slice(0, c.start) + sign + (c.end > c.start ? now.slice(c.start, c.end) + sign : "") + now.slice(c.end);
    };
    const bold = (s: string) => run(s, (a, f, t) => mark(a, f, t, "**"));
    expect(bold("a |bc| d")).toBe("a **|bc|** d");
    expect(bold("a **|bc|** d")).toBe("a |bc| d");
    expect(bold("a |**bc**| d")).toBe("a |bc| d");
    expect(bold("a |bc |d")).toBe("a **|bc|** d");
    expect(bold("wo|rd")).toBe("**|word|**");
    expect(bold("|")).toBe("**|**");
    expect(bold("|- a|")).toBe("- **|a|**");
    expect(bold("|- a\n\n  - [ ] b |\nc")).toBe("|- **a**\n\n  - [ ] **b**| \nc");
    expect(bold("|- **a**\n> **b**|")).toBe("|- a\n> b|");
    expect(bold("|**a**\nb|")).toBe("|**a**\n**b**|");
    expect(bold("|**a\nb**|")).toBe("|a\nb|");
    const list = (s: string) => run(s, (a, f, t) => prefix(a, f, t, "list"));
    expect(list("a\nb|c\nd")).toBe("a\n- b|c\nd");
    expect(list("|a\n\nb|")).toBe("|- a\n\n- b|");
    expect(list("|- a\n- b|")).toBe("|a\nb|");
    expect(list("|")).toBe("- |");
    expect(list("  1. a|")).toBe("  - a|");
    expect(run("- a|", (a, f, t) => prefix(a, f, t, "task"))).toBe("- [ ] a|");
    expect(run("- [x] a|", (a, f, t) => prefix(a, f, t, "task"))).toBe("a|");
    expect(run("# a|", (a, f, t) => prefix(a, f, t, "heading"))).toBe("## a|");
    expect(run("## a|", (a, f, t) => prefix(a, f, t, "heading"))).toBe("a|");
    const enter = (s: string) => run(s, (a, at) => newline(a, at));
    expect(enter("- a|")).toBe("- a\n- |");
    expect(enter("- a|b")).toBe("- a\n- |b");
    expect(enter("  - [x] a|\nb")).toBe("  - [x] a\n  - [ ] |\nb");
    expect(enter("9. a|")).toBe("9. a\n10. |");
    expect(enter("- a\n- |")).toBe("- a\n|");
    expect(enter("> a|")).toBe("> a\n> |");
    expect(enter("> |")).toBe("|");
    expect(enter("a|")).toBeNull();
    expect(enter("-a|")).toBeNull();
    expect(run("- a\n- b|", (a, f, t) => indent(a, f, t, false))).toBe("- a\n    - b|");
    expect(run("- a\n    - b|", (a, f, t) => indent(a, f, t, true))).toBe("- a\n- b|");
    expect(run("a|", (a, f, t) => indent(a, f, t, false))).toBeNull();
    // In tables the cursor is "^".
    const tab = (s: string, back = false) => run(s, (a, f, t) => indent(a, f, t, back), "^");
    const row = (s: string) => run(s, (a, at) => newline(a, at), "^");
    const table = (row: string, head = "| a | b |") => `${head}\n|---|---|\n${row}`;
    expect(tab(table("| c | d |", "| a^ | b |"))).toBe(table("| c | d |", "| a | ^b^ |"));
    expect(tab(table("| c | d |", "| a | b^ |"))).toBe(table("| ^c^ | d |"));
    expect(tab(table("| c | d^ |"))).toBe(table("| c | d |\n| ^ |  |"));
    expect(tab(table("| c^ | d |"), true)).toBe(table("| c | d |", "| a | ^b^ |"));
    expect(tab(table("| c | d^ |"), true)).toBe(table("| ^c^ | d |"));
    expect(tab(table("| c^ | \\| |"))).toBe(table("| c | ^\\|^ |"));
    expect(row(table("| c^ | d |\n\nend"))).toBe(table("| c | d |\n| ^ |  |\n\nend"));
    expect(row(table("| c | d |", "| a^ | b |"))).toBe(table("| ^ |  |\n| c | d |"));
    expect(row(table("| ^ |  |\n\nend"))).toBe(table("^\n\nend"));
    expect(row("a | b^")).toBeNull();
    const erase = (s: string) => run(s, (a, at) => eraseCell(a, at), "^");
    expect(erase(table("| c | d |", "| a | ^b |"))).toBe(table("| c | d |", "| a | ^b |"));
    expect(erase(table("| c | d |", "| a | b^ |"))).toBeNull();
    expect(erase(table("| c | \\|^ |"))).toBeNull();
    expect(erase(table("| c | d |\n|  | ^ |\n\nend"))).toBe(table("| c | d^ |\n\nend"));
    expect(erase(table("|  | ^ |"))).toBe(table("", "| a | b^ |").trimEnd());
    expect(erase("text\n\n| ^ |  |\n| --- | --- |\n|  |  |")).toBe("text\n\n^");
    expect(erase("a | ^b")).toBeNull();
    expect(run("text^", addTable, "^")).toBe("text\n\n| ^A^ | B |\n| --- | --- |\n|  |  |\n|  |  |");
    expect(run("text\n\n^\nmore", addTable, "^")).toBe("text\n\n| ^A^ | B |\n| --- | --- |\n|  |  |\n|  |  |\n\nmore");
    expect(run("see |this| too", link)).toBe("see [this](|) too");
    expect(run("|https://a.b|", link)).toBe("[|](https://a.b)");
    expect(run("a|", link)).toBe("a[|]()");
    expect(run("see |this|", (a, f, t) => link(a, f, t, "https://a.b"))).toBe("see [this](https://a.b)|");
  });
});

/* ---------- In the app ---------- */

const card = (p: Page) => p.locator("article").last();
/** Not in a dialog that is still fading. */
const here = (p: Page) => p.locator(":not(dialog:not([open]) *)");
const title = (p: Page) => p.getByLabel("Title").and(here(p));
const field = (p: Page) => p.getByLabel("Text", { exact: true }).and(here(p));
/** What is in the field, with all marks. */
const hasText = (p: Page, text: string) => expect.poll(() => field(p).evaluate((el: any) => el.cmTile.root.view.state.doc.toString())).toBe(text);
const page = (p: Page) => p.getByRole("dialog").getByRole("document");
const status = (p: Page) => p.getByRole("dialog").getByRole("status");
const close = (p: Page) => p.getByRole("dialog").getByRole("button", { name: "Close" }).click();

async function open(p: Page) {
  await p.getByRole("button", { name: "Add", exact: true }).click();
  await p.getByRole("menuitem", { name: "Snippet" }).click();
  await expect(title(p)).toBeFocused();
}
async function create(p: Page, name: string, text: string) {
  await open(p);
  await title(p).fill(name);
  await field(p).fill(text);
  await close(p);
  await expect(p.getByTitle("Saved", { exact: true })).not.toHaveCount(0);
}
async function menu(p: Page, item: string) {
  await card(p).locator("strong, .text").first().click({ button: "right" });
  await p.getByRole("menuitem", { name: item, exact: true }).click();
}
async function share(p: Page) {
  await menu(p, "Public link");
  await p.getByRole("button", { name: "Create link" }).click();
  const url = await p.getByRole("textbox", { name: "Read-only link" }).inputValue();
  await p.getByRole("button", { name: "Close" }).last().click();
  return url;
}
const visit = async (browser: Browser, url: string) => {
  const p = await (await browser.newContext()).newPage();
  await p.goto(url);
  return p;
};

test("a snippet is written, read and changed @phone", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  await open(a);
  await a.keyboard.type("Moving out");
  await a.keyboard.press("Enter");
  await expect(field(a)).toBeFocused(); // the editor may still be loading
  await a.keyboard.type("## Keys\n\n- [ ] landlord\nneighbour\n");
  await hasText(a, "## Keys\n\n- [ ] landlord\n- [ ] neighbour\n- [ ] ");
  await a.keyboard.press("Enter");
  await a.keyboard.type("Some words");
  // The editor takes an iPhone for a Mac, also when the test runs on Linux.
  await a.keyboard.press(test.info().project.name === "iphone" ? "Meta+b" : "ControlOrMeta+b");
  await hasText(a, "## Keys\n\n- [ ] landlord\n- [ ] neighbour\nSome **words**");
  // It saves by itself.
  await expect(status(a)).toHaveText("Saved", { timeout: 10_000 });
  await expect(card(b).getByText("Moving out")).toBeVisible();
  await a.getByRole("button", { name: "Read" }).click();
  await expect(page(a).getByRole("heading", { name: "Keys" })).toBeVisible();
  await page(a).getByRole("checkbox").nth(1).click();
  await expect(page(a).getByRole("checkbox").nth(1)).toBeChecked();
  await close(a);
  await expect(a.getByRole("dialog")).toHaveCount(0);
  await expect(card(b).getByRole("checkbox").nth(1)).toBeChecked();
  // In the chat too.
  await card(b).getByRole("checkbox").first().click();
  await expect(card(a).getByRole("checkbox").first()).toBeChecked();
  await expect(card(a).getByText("edited")).toHaveCount(0);

  await card(b).getByRole("button", { name: "Open" }).click();
  await expect(page(b).getByRole("checkbox", { checked: true })).toHaveCount(2);
  await b.getByRole("button", { name: "Edit" }).click();
  await expect(field(b)).toBeFocused();
  await hasText(b, "## Keys\n\n- [x] landlord\n- [x] neighbour\nSome **words**");
  await title(b).fill("Moving in");
  await b.keyboard.press("Escape");
  await expect(card(a).locator("strong").first()).toHaveText("Moving in");
});

test("the text is drawn while it's written, with its marks only at the cursor", async ({ server, browser }) => {
  await server.seed(1, () => "# Trip\n\nGo **now** to [Rome](https://example.com/rome)\n\n## Bags\n\n- [ ] blue\n- red\n\n| What | Price |\n|---|--:|\n| *Train* | 90 |\n\n```js\nlet a;\n```\n\nend");
  const a = await server.device(browser);
  await card(a).getByRole("button", { name: "Open" }).click();
  await a.getByRole("button", { name: "Edit" }).click();
  await expect(field(a)).toBeFocused();
  const shown = () => field(a).evaluate((el) => (el as HTMLElement).innerText.replace(/[\u200b\ufeff]/g, ""));
  await expect(field(a).locator(".cm-bold")).toHaveText("now");
  await a.keyboard.press("ControlOrMeta+End");
  const clean = await shown();
  for (const mark of ["**", "##", "](", "- [", "|", "---", "```", "*"]) expect(clean, mark).not.toContain(mark);
  expect(clean).toContain("Rome");
  // The marks come where the cursor is, and only there.
  await field(a).getByText("Bags").click();
  expect(await shown()).toContain("## Bags");
  expect(await shown()).not.toContain("**");
  await field(a).getByText("now").click();
  expect(await shown()).toContain("**now**");
  expect(await shown()).not.toContain("##");

  // A tick, which can be taken back.
  await field(a).getByRole("checkbox").click();
  const all = (change: (text: string) => string) => hasText(a, change("Go **now** to [Rome](https://example.com/rome)\n\n## Bags\n\n- [ ] blue\n- red\n\n| What | Price |\n|---|--:|\n| *Train* | 90 |\n\n```js\nlet a;\n```\n\nend"));
  await all((t) => t.replace("[ ]", "[x]"));
  await a.keyboard.press("ControlOrMeta+z");
  await all((t) => t);
  // A link opens, and doesn't tell anybody where it came from.
  await a.context().route("https://example.com/**", (r) => r.fulfill({ body: "Rome" }));
  const [tab] = await Promise.all([a.context().waitForEvent("page"), field(a).getByText("Rome").click()]);
  expect(tab.url()).toBe("https://example.com/rome");
  expect(await tab.evaluate(() => [window.opener, document.referrer])).toEqual([null, ""]);
  await tab.close();

  // In a table: the next cell, a new row, and out of it.
  await field(a).getByText("Train").click();
  await a.keyboard.press("Tab");
  await a.keyboard.type("80");
  await a.keyboard.press("Tab");
  await a.keyboard.type("Bus");
  await a.keyboard.press("Tab");
  await a.keyboard.type("7");
  await all((t) => t.replace("90 |", "80 |\n| Bus | 7 |"));
  const [row, head] = [field(a).locator(".cm-row").last(), field(a).locator(".cm-head")];
  const edges = (l: typeof row) => l.locator(".cm-cell").evaluateAll((all) => all.map((c) => Math.round(c.getBoundingClientRect().right)));
  expect(await edges(row)).toEqual(await edges(head));
  // Up over the line that nobody sees.
  await a.keyboard.press("ArrowUp");
  await a.keyboard.press("ArrowUp");
  await a.keyboard.type("!");
  await expect(head).toContainText("!");
  await a.keyboard.press("ArrowDown");
  await a.keyboard.type("?");
  await expect(field(a).locator(".cm-row").nth(1)).toContainText("?");
  await a.keyboard.press("ControlOrMeta+z");
  await a.keyboard.press("ControlOrMeta+z");
  await field(a).getByText("Bus").click();
  await a.keyboard.press("Enter");
  await a.keyboard.press("Enter");
  await a.keyboard.type("after");
  await expect.poll(shown).toContain("after");

  // One backspace takes away a sign.
  await field(a).getByText("blue").click();
  await a.keyboard.press("Home");
  await a.keyboard.press("Backspace");
  await expect(field(a).getByRole("checkbox")).toHaveCount(0);
  await expect.poll(shown).toMatch(/^blue$/m);
});

test("two devices write at once, also offline", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  await create(a, "Plan", "first\n\nsecond\n\nthird");
  for (const p of [a, b]) {
    await card(p).getByRole("button", { name: "Open" }).click();
    await p.getByRole("button", { name: "Edit" }).click();
    await hasText(p, "first\n\nsecond\n\nthird");
  }
  // The cursor of the other one stays in its line.
  await b.keyboard.press("ControlOrMeta+End");
  await a.keyboard.press("ControlOrMeta+Home");
  await a.keyboard.type("The ");
  await close(a);
  await hasText(b, "The first\n\nsecond\n\nthird");
  await b.keyboard.type(" one");
  await hasText(b, "The first\n\nsecond\n\nthird one");
  // Otherwise both change the same line below, and both lines stay.
  await expect(card(a).locator(".markdown")).toHaveText(/third one\s*$/, { timeout: 10_000 });
  await b.context().setOffline(true);
  await b.keyboard.type("!");
  await close(b);
  await card(a).getByRole("button", { name: "Open" }).click();
  await a.getByRole("button", { name: "Edit" }).click();
  await field(a).fill("The first\n\n2nd\n\nthird one");
  await close(a);
  await expect(a.getByTitle("Saved", { exact: true })).toBeVisible();
  await b.context().setOffline(false);
  for (const p of [a, b]) await expect(card(p).locator(".markdown")).toHaveText(/The first\s*2nd\s*third one!\s*$/, { timeout: 15_000 });
});

test("what was written before a crash comes back", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Diary", "Monday");
  await menu(a, "Edit");
  await expect(field(a)).toBeFocused();
  await a.keyboard.type(" was fine");
  await a.waitForTimeout(400);
  // Like a crash: nothing gets to know about it.
  const left = await a.evaluate(() => localStorage.getItem("snippet")!);
  expect(JSON.parse(left).body).toBe("# Diary\n\nMonday was fine");
  const again = await a.context().newPage();
  await a.close({ runBeforeUnload: false });
  await again.addInitScript((left) => sessionStorage.getItem("once") ?? (sessionStorage.setItem("once", "1"), localStorage.setItem("snippet", left)), left);
  await again.goto(server.url);
  await expect(card(again).locator(".markdown")).toHaveText("Monday was fine");
  await expect(again.locator("article")).toHaveCount(1);
  await expect.poll(() => again.evaluate(() => localStorage.getItem("snippet"))).toBeNull();
});

test("a long note becomes a snippet, before or after it is sent", async ({ server, browser }) => {
  const a = await server.device(browser);
  const note = a.getByLabel("Note", { exact: true });
  await note.fill("short");
  await expect(a.getByRole("button", { name: "Open as a snippet" })).toHaveCount(0);
  await note.fill("Report\n\none\ntwo\nthree");
  await a.getByRole("button", { name: "Open as a snippet" }).click();
  await expect(title(a)).toHaveValue("Report");
  await hasText(a, "one\ntwo\nthree");
  await close(a);
  await expect(note).toHaveValue("");
  await expect(card(a).locator("strong")).toHaveText("Report");

  await note.fill("one\ntwo\nthree\nfour");
  await a.keyboard.press("Enter");
  await expect(a.locator("article")).toHaveCount(2);
  await menu(a, "Turn into a snippet");
  await expect(title(a)).toBeFocused();
  await a.keyboard.type("Numbers");
  await close(a);
  await expect(card(a).locator("strong")).toHaveText("Numbers");
  // The arrow opens it again, and an empty new one leaves nothing.
  await note.focus();
  await a.keyboard.press("ArrowUp");
  await hasText(a, "one\ntwo\nthree\nfour");
  await close(a);
  await open(a);
  await close(a);
  await expect(a.locator("article")).toHaveCount(2);
});

test("snippets have a filter in the search", async ({ server, browser }) => {
  await server.seed(3, (i) => ["# Recipe\n\nflour and *eggs*", "eggs", "# Letter\n\nDear Eva"][i]);
  const a = await server.device(browser);
  await expect(a.locator("article")).toHaveCount(3);
  await a.getByRole("button", { name: "Search" }).click();
  const all = a.getByRole("list", { name: "Matches" }).getByRole("button");
  await a.getByRole("button", { name: "Snippets" }).click();
  await expect(all).toHaveText([/^Letter\s+Dear Eva/, /^Recipe\s+flour/]);
  await a.keyboard.type("egg");
  await expect(all).toHaveText([/^Recipe/]);
  await expect(card(a).page().locator("article mark")).toHaveText(["egg"]);
  await all.click();
  await expect(page(a).getByRole("heading", { name: "Recipe" })).toBeVisible();
  await close(a);
  await a.getByRole("button", { name: "Close search" }).click();
  await a.getByRole("button", { name: "Search" }).click();
  await expect(a.getByRole("button", { name: "Snippets" })).toHaveAttribute("aria-pressed", "false");
});

test("a link to a snippet is free, only for reading, and follows its changes @phone", async ({ server, browser }) => {
  const a = await server.device(browser);
  await create(a, "Rules", "1. Be nice\n\n```\nlet x = 1;\n```");
  await menu(a, "Public link");
  await expect(a.getByRole("dialog").getByRole("heading", { level: 2 })).toHaveText(["Read-only link"]);
  await a.keyboard.press("Escape");
  const url = await share(a);
  const v = await visit(browser, url);
  await expect(v).toHaveTitle("Rules");
  await expect(v.locator("article")).toContainText("Be nice");
  await expect(v.getByRole("button", { name: "Copy", exact: true })).toBeVisible();
  const download = v.waitForEvent("download");
  await v.getByRole("button", { name: "Save as .md" }).click();
  expect((await download).suggestedFilename()).toBe("Rules.md");

  // One change is one request, and the link shows it.
  const sent: string[] = [];
  a.on("request", (r) => r.url().includes("/api/") && sent.push(`${r.method()} ${new URL(r.url()).pathname.replace(/[\w-]{30,}/, "id")}`));
  await menu(a, "Edit");
  await expect(field(a)).toBeFocused();
  await a.keyboard.press("ControlOrMeta+End");
  await a.keyboard.type("\n2. Share");
  await close(a);
  await expect(a.getByTitle("Saved", { exact: true })).toBeVisible();
  await a.waitForTimeout(500);
  expect(sent).toEqual(["PATCH /api/messages/id"]);
  await v.reload();
  await expect(v.locator("article")).toContainText("Share");

  await a.getByRole("button", { name: "Settings" }).click();
  await a.getByRole("button", { name: /Public links/ }).click();
  await expect(a.getByRole("dialog").getByText("Rules")).toBeVisible();
  await a.keyboard.press("Escape");
  await menu(a, "Public link");
  await a.getByRole("button", { name: "Revoke" }).click();
  await a.getByRole("button", { name: "Revoke" }).last().click();
  await expect(a.getByRole("button", { name: "Create link" })).toBeVisible();
  await v.reload();
  await expect(v.getByRole("alert")).toContainText("This link doesn't work");
});

test("a snippet can't do anything to whoever reads it", async ({ server, browser }) => {
  const evil = [
    "[a](javascript:alert(1)) [b](JaVaScRiPt&colon;alert(1)) [c](data:text/html,x) [d](//example.com) [ok](https://example.com/?a=1&amp;b=2) <https://example.org>",
    "<img src=x onerror=alert(1)> <script>alert(1)</script>",
    "<div onclick=alert(1)>\nraw\n</div>",
    "![secret](https://example.com/pixel.png)",
    "a &lt;b&gt; &copy; `&lt;`",
    "> ".repeat(60) + "deep",
  ].join("\n\n");
  await server.seed(1, () => `# <b>Title</b>\n\n${evil}`);
  const a = await server.device(browser);
  const [asked, said]: string[][] = [[], []];
  for (const e of ["request"] as const) a.on(e, (r) => asked.push(r.url()));
  a.on("dialog", (d) => (said.push(d.message()), d.dismiss()));
  const url = await share(a);
  const v = await visit(browser, url);
  v.on("request", (r) => asked.push(r.url()));
  await card(a).getByRole("button", { name: "Open" }).click();
  for (const where of [page(a), v.locator("article")]) {
    await expect(where.getByRole("heading").first()).toHaveText("<b>Title</b>");
    await expect(where.locator("a")).toHaveCount(3);
    expect(await where.locator("a").evaluateAll((all) => all.map((x) => (x as HTMLAnchorElement).href))).toEqual(["https://example.com/?a=1&b=2", "https://example.org/", "https://example.com/pixel.png"]);
    expect(await where.locator("a").first().getAttribute("rel")).toBe("nofollow noopener noreferrer");
    await expect(where.locator(".markdown :is(img, script, [onclick])")).toHaveCount(0);
    await expect(where).toContainText("a <b> © &lt;");
    await expect(where).toContainText("deep");
  }
  expect(asked.filter((u) => u.includes("example."))).toEqual([]);
  expect(said).toEqual([]);
  // The parser gives up here, and the text is still there.
  await close(a);
  await create(a, "Deeper", "> ".repeat(4000) + "bottom");
  await expect(card(a).locator(".markdown")).toContainText("> > >");
});

test("a long text opens quickly, and says when it's too long for a link", async ({ server, browser }) => {
  const part = (i: number) => `## Part ${i}\n\nSome *words* with a [link](https://example.com/${i}) and more of them to read.\n\n- one\n- two\n\n`;
  await server.seed(1, () => `# Book\n\n${Array.from({ length: 3000 }, (_, i) => part(i)).join("")}`);
  const a = await server.device(browser);
  await expect(card(a).locator(".markdown")).toBeVisible();
  expect(await card(a).locator(".block").count()).toBeLessThan(60);
  const start = Date.now();
  await card(a).getByRole("button", { name: "Open" }).click();
  await expect(page(a).getByText("Part 0")).toBeVisible();
  expect(Date.now() - start).toBeLessThan(4000);
  // The field has only what is on the screen, and going there and back takes a moment, no matter how long the text is.
  const from = Date.now();
  await a.getByRole("button", { name: "Edit" }).click();
  await expect(field(a)).toBeFocused();
  await a.getByRole("button", { name: "Read" }).click();
  await expect(page(a).getByText("Part 0")).toBeVisible();
  expect(Date.now() - from).toBeLessThan(1500);
  // The rest of it comes while the browser is idle.
  await expect(page(a).locator(".block")).toHaveCount(9000, { timeout: 20_000 });
  await expect(page(a).getByText("Part 0")).toBeInViewport();
  await a.getByRole("button", { name: "Edit" }).click();
  expect(await field(a).locator(".cm-line").count()).toBeLessThan(200);
  await a.keyboard.type("x");
  await close(a);
  await expect(a.getByTitle("Saved", { exact: true })).toBeVisible({ timeout: 15_000 });
  await menu(a, "Edit");
  await field(a).fill("č".repeat(210_000));
  await close(a);
  await menu(a, "Public link");
  await expect(a.getByText("too long for a link")).toBeVisible();
  await expect(a.getByRole("button", { name: "Create link" })).toBeDisabled();
});
