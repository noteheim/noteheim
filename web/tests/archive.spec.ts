import { expect, type Page } from "@playwright/test";
import { test } from "./server";

const notes = (p: Page) => p.locator("article");
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
async function write(p: Page, text: string) {
  await p.getByLabel("Note", { exact: true }).fill(text);
  await p.getByRole("button", { name: "Save", exact: true }).click();
  await expect(notes(p).last()).toContainText(text);
}
async function menu(p: Page, text: string, item: string) {
  await notes(p).filter({ hasText: text }).getByRole("button", { name: "Message options" }).click();
  await p.getByRole("menuitem", { name: item, exact: true }).click();
}
/** From search, where the button is only when there is something in the archive. */
async function open(p: Page) {
  await p.getByRole("button", { name: "Search", exact: true }).click();
  await p.getByRole("button", { name: "Archive", exact: true }).click();
  await expect(p.getByRole("heading", { name: "Archive" })).toBeVisible();
}
const back = (p: Page) => p.getByRole("button", { name: "Back to the chat" }).click();

test("an archived note leaves the chat on all devices, and comes back", async ({ server, browser }) => {
  const [pc, phone] = [await server.device(browser), await server.device(browser)];
  await write(pc, "milk");
  await write(pc, "bread");
  await expect(notes(phone)).toHaveCount(2);
  await menu(pc, "milk", "Archive");
  for (const p of [pc, phone]) await expect(notes(p)).toHaveText([/bread/]);

  await open(phone);
  await expect(notes(phone)).toHaveText([/milk/]);
  await expect(phone.getByText("edited")).toHaveCount(0);
  await expect(phone.getByLabel("Note", { exact: true })).toBeHidden();
  // A change keeps it there.
  await menu(phone, "milk", "Edit");
  await phone.getByLabel("Note", { exact: true }).fill("oat milk");
  await phone.keyboard.press("Enter");
  await expect(notes(phone)).toHaveText([/oat milk/]);
  await expect(saved(phone)).toHaveCount(1);
  await open(pc);
  await expect(notes(pc)).toHaveText([/oat milk/]);
  await pc.reload();
  await expect(notes(pc)).toHaveText([/bread/]);

  await menu(phone, "oat milk", "Unarchive");
  await expect(notes(phone)).toHaveCount(0);
  await expect(phone.getByText("Nothing is archived")).toBeVisible();
  await phone.keyboard.press("Escape");
  await phone.getByRole("button", { name: "Search", exact: true }).click();
  await phone.waitForTimeout(300);
  await expect(phone.getByRole("button", { name: "Archive", exact: true })).toHaveCount(0);
  await phone.keyboard.press("Escape");
  for (const p of [pc, phone]) await expect(notes(p)).toHaveText([/oat milk/, /bread/]);
});

test("archived without a connection, several at once, and found again", async ({ server, browser }) => {
  const page = await server.device(browser);
  for (const text of ["red apple", "green apple", "pear"]) await write(page, text);
  await expect(saved(page)).toHaveCount(3);
  await page.context().setOffline(true);
  await menu(page, "red apple", "Select");
  await notes(page).filter({ hasText: "pear" }).click();
  await page.getByRole("button", { name: "Archive", exact: true }).click();
  await expect(notes(page)).toHaveText([/green apple/]);
  await open(page);
  await expect(notes(page)).toHaveText([/red apple/, /pear/]);
  await back(page);
  await page.context().setOffline(false);

  await page.getByRole("button", { name: "Search", exact: true }).click();
  await page.getByPlaceholder("Search messages and files").fill("apple");
  await expect(page.getByLabel("Matches").getByRole("button")).toHaveText([/green apple/, /red apple/]);
  await expect(page.getByLabel("Matches").getByRole("button").filter({ has: page.getByLabel("In the archive") })).toHaveText([/red apple/]);
  // Going to a match opens the archive or the chat, whichever it's in.
  await page.getByRole("button", { name: "Older match" }).click();
  await expect(notes(page)).toHaveText([/red apple/, /pear/]);
  await page.getByRole("button", { name: "Newer match" }).click();
  await expect(notes(page)).toHaveText([/green apple/]);
  await page.getByLabel("Matches").getByRole("button").last().click();
  await page.getByRole("button", { name: "Close search" }).click();
  await expect(page.getByRole("heading", { name: "Archive" })).toBeVisible();
  // From the archive it finds the chat too.
  await page.getByRole("button", { name: "Search", exact: true }).click();
  await page.getByPlaceholder("Search messages and files").fill("green");
  await expect(page.getByLabel("Matches").getByRole("button")).toHaveText([/green apple/]);
  await page.getByLabel("Matches").getByRole("button").click();
  await expect(notes(page)).toHaveText([/green apple/]);
});

test("notes from before the last hundreds are in the archive, and the chat goes on above them", async ({ server, browser }) => {
  await server.seed(1);
  const { call, notes: lock } = await server.client();
  const old = Array.from({ length: 300 }, (_, i) => {
    const id = crypto.randomUUID();
    return { id, data: lock.seal(id, { body: `old ${i}.`, files: [], archived_at: 1 } as never) };
  });
  for (let i = 0; i < 300; i += 200) await call("PUT", "/api/messages", { messages: old.slice(i, i + 200) });
  const page = await server.device(browser);
  await expect(notes(page)).toHaveText([/message 0\./]);
  await page.reload(); // from the database, a part at a time
  await expect(notes(page)).toHaveText([/message 0\./]);
  await open(page);
  await expect(notes(page).last()).toContainText("old 299.");
  await page.getByRole("button", { name: "Search", exact: true }).click();
  await page.getByPlaceholder("Search messages and files").fill("old 0.");
  await expect(page.locator("article mark")).toHaveText(["old", "0"]);
});

test("a reminder opens the archive", async ({ server, browser }) => {
  const page = await server.device(browser);
  await write(page, "dentist");
  await menu(page, "dentist", "Archive");
  await expect(notes(page)).toHaveCount(0);
  await open(page);
  await expect(saved(page)).toHaveCount(1);
  const id = (await notes(page).getAttribute("id"))!.slice(2);
  await page.goto(`${server.url}/?note=${id}`);
  await expect(page.getByRole("heading", { name: "Archive" })).toBeVisible();
  await expect(notes(page)).toHaveText([/dentist/]);
});

test("a pinned message leaves the bar while it's archived", async ({ server, browser }) => {
  const [pc, phone] = [await server.device(browser), await server.device(browser)];
  const bar = (p: Page) => p.locator(".pins button");
  for (const text of ["milk", "bread"]) await write(pc, text);
  await menu(pc, "milk", "Pin");
  for (const p of [pc, phone]) await expect(bar(p)).toHaveText("milk");
  await menu(pc, "milk", "Archive");
  for (const p of [pc, phone]) await expect(bar(p)).toHaveCount(0);

  // The bar belongs to the chat.
  await menu(phone, "bread", "Pin");
  await expect(bar(pc)).toHaveText("bread");
  await open(pc);
  await expect(bar(pc)).toHaveCount(0);
  await notes(pc).getByRole("button", { name: "Message options" }).click();
  await expect(pc.getByRole("menuitem", { name: /pin/i })).toHaveCount(0);
  await pc.getByRole("menuitem", { name: "Unarchive", exact: true }).click();
  await back(pc);
  for (const p of [pc, phone]) await expect(bar(p)).toContainText("bread");
  await menu(pc, "bread", "Unpin");
  for (const p of [pc, phone]) await expect(bar(p)).toHaveText("milk");
});
