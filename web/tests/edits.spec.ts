import { expect, type Page } from "@playwright/test";
import { written } from "../src/lib/geo";
import { formatPoll } from "../src/lib/poll";
import { excerpt } from "../src/lib/text";
import type { Op } from "../src/lib/types";
import { test } from "./server";

const note = (p: Page) => p.getByLabel("Note", { exact: true });
const bubble = (p: Page, text: string) => p.locator("article").filter({ hasText: text });
async function write(p: Page, text: string) {
  await note(p).fill(text);
  await note(p).press("Enter");
  await expect(bubble(p, text.split("\n")[0]).getByTitle("Saved")).toBeVisible();
}
async function change(p: Page, old: string, text: string) {
  await bubble(p, old).click({ button: "right", position: { x: 12, y: 12 } });
  await p.getByRole("menuitem", { name: "Edit", exact: true }).click();
  await expect(note(p)).toHaveValue(old);
  await note(p).fill(text);
}

test("a change of a note is merged with others, and a result shows its match", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  const op = { kind: "edit", id: "a", base: "one\n\n  two", body: "one!\n\n  two" } as Op;
  expect(written("one\n\n  two\nthree", op)).toBe("one!\n\n  two\nthree");
  expect(written("other", { ...op, base: undefined })).toBe(op.body); // from before there was a base
  const link = "https://shop.example.com/customers/2026/december/orders/invoice-4711.pdf";
  expect(excerpt(`${link} for the tax`, "invoice")).toBe("…rs/2026/december/orders/invoice-4711.pdf for the tax");
  expect(excerpt("some of the many words before the invoice", "invoice")).toBe("…many words before the invoice");
});

test("two devices change the same note, and both changes stay", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  await write(a, "code 1\n\nend");
  await change(a, "code 1\n\nend", "code 1\n\nend, really");
  await a.reload(); // what was being written comes back, and still knows what it was made from
  await expect(note(a)).toHaveValue("code 1\n\nend, really");
  await change(b, "code 1\n\nend", "code 1\nalarm 2\n\nend");
  await note(b).press("Enter");
  await expect(bubble(a, "alarm 2")).toBeVisible();
  await note(a).press("Enter");
  for (const p of [a, b]) await expect(bubble(p, "code 1").locator(".text")).toContainText(/code 1\s+alarm 2\s+end, really/);
});

test("editing another note saves the first change", async ({ server, browser }) => {
  const p = await server.device(browser);
  await write(p, "first");
  await write(p, "second");
  await note(p).fill("draft");
  await change(p, "first", "first and more");
  await change(p, "second", "second");
  await expect(bubble(p, "first and more")).toBeVisible();
  await p.getByRole("button", { name: "Cancel editing" }).click();
  await expect(note(p)).toHaveValue("draft");
  await expect(bubble(p, "second")).not.toContainText("edited");
});

test("undo brings ticks back", async ({ server, browser }) => {
  const p = await server.device(browser);
  await note(p).fill("- [x] bread\n- [ ] milk\n- [x] eggs");
  await note(p).press("Enter");
  await p.getByRole("button", { name: "Add item" }).click();
  const [items, ticks] = [p.getByLabel("Items, one on each line"), p.getByRole("dialog").getByRole("checkbox")];
  await expect(items).toBeFocused();
  await p.keyboard.press("ControlOrMeta+a");
  await p.keyboard.press("Delete");
  await expect(ticks).toHaveCount(1);
  await p.keyboard.press("ControlOrMeta+z");
  await expect(ticks).toHaveCount(4);
  expect(await ticks.evaluateAll((all) => all.map((t) => (t as HTMLInputElement).checked))).toEqual([true, false, true, false]);
});

test("a poll that nobody has seen ends on time", async ({ server, browser }) => {
  const p = await server.device(browser);
  const { call, notes } = await server.client();
  const id = crypto.randomUUID();
  const body = formatPoll({ question: "Lunch?", options: ["Pizza", "Sushi"], names: "none", multiple: false, adding: false, revote: true, shuffle: false, right: null, until: Date.now() + 4000 });
  await call("PUT", "/api/messages", { messages: [{ id, data: notes.seal(id, { body, files: [] }) }] });
  await expect(p.getByRole("button", { name: "Vote" })).toBeVisible();
  await expect(p.getByText("Ended")).toBeVisible();
  await expect(p.getByRole("button", { name: "Vote" })).toHaveCount(0);
});
