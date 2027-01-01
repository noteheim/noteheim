import { expect, type Page } from "@playwright/test";
import { test } from "./server";

const bar = (p: Page) => p.locator(".pins button");
const pinned = (p: Page) => p.locator("article").getByTitle("Pinned", { exact: true });
async function write(p: Page, text: string) {
  await p.getByLabel("Note", { exact: true }).fill(text);
  await p.getByRole("button", { name: "Save", exact: true }).click();
  await expect(p.getByTitle("Saved", { exact: true }).last()).toBeVisible();
}
async function menu(p: Page, text: string, item: string) {
  await p.locator("article").filter({ hasText: text }).getByRole("button", { name: "Message options" }).click();
  await p.getByRole("menuitem", { name: item, exact: true }).click();
}

test("a pin shows on all devices, and stays when the message is edited", async ({ server, browser }) => {
  const [pc, phone] = [await server.device(browser), await server.device(browser)];
  await write(pc, "milk");
  await write(pc, "wifi password");
  await expect(phone.locator("article")).toHaveCount(2);
  await expect(bar(pc)).toHaveCount(0);

  await menu(pc, "milk", "Pin");
  for (const p of [pc, phone]) await expect(bar(p)).toHaveText("milk");
  await expect(pc.getByText("edited")).toHaveCount(0);

  // Pinned on one device while the other one, offline, edits it: both stay.
  await phone.context().setOffline(true);
  await menu(phone, "wifi", "Edit");
  await phone.getByLabel("Note", { exact: true }).fill("wifi: 12345");
  await phone.keyboard.press("Enter");
  await menu(pc, "wifi", "Pin");
  await expect(bar(pc)).toContainText("wifi password");
  await phone.context().setOffline(false);
  for (const p of [pc, phone]) {
    await expect(bar(p)).toContainText("wifi: 12345");
    await expect(pinned(p)).toHaveCount(2);
  }

  // Several are a list, the last one first.
  await bar(phone).click();
  const list = phone.getByRole("list", { name: "Pinned messages" });
  await expect(list.getByRole("button")).toHaveText([/wifi: 12345/, /milk/]);
  await phone.keyboard.press("Escape");
  await expect(list).toHaveCount(0);

  await menu(phone, "wifi", "Unpin");
  for (const p of [pc, phone]) await expect(bar(p)).toHaveText("milk");
  await menu(pc, "milk", "Delete");
  await pc.getByRole("alertdialog").getByRole("button", { name: "Delete" }).click();
  for (const p of [pc, phone]) await expect(bar(p)).toHaveCount(0);
});

test("an old pinned message is found again", async ({ server, browser }) => {
  await server.seed(1, () => "the oldest one");
  const page = await server.device(browser);
  await menu(page, "the oldest one", "Pin");
  await expect(pinned(page)).toHaveCount(1);
  await expect(page.getByTitle("Saved", { exact: true })).toHaveCount(1);
  await server.seed(400);
  await expect(page.getByText("message 399.")).toBeVisible();

  // Once on the device that had it, and once on a new one that gets it with all the others.
  await page.reload();
  for (const p of [page, await server.device(browser)]) {
    await expect(p.getByText("message 399.")).toBeVisible();
    await expect(p.locator("article").filter({ hasText: "the oldest one" })).not.toBeInViewport();
    await expect(bar(p)).toHaveText("the oldest one");
    await bar(p).click();
    await expect(p.locator("article").filter({ hasText: "the oldest one" })).toBeInViewport();
  }
});

test("the pinned message makes room while scrolling up", async ({ server, browser }) => {
  await server.seed(60);
  const page = await server.device(browser);
  await menu(page, "message 59.", "Pin");
  await expect(bar(page)).toBeVisible();
  const scroll = (by: number) => page.locator(".scroller").evaluate((e, by) => e.scrollBy({ top: by, behavior: "instant" }), by);
  await scroll(-400);
  await expect(bar(page)).toHaveCount(0);
  await scroll(100);
  await expect(bar(page)).toBeVisible();
  // The room it leaves at the oldest message doesn't bring it back.
  await scroll(-100_000);
  await expect(bar(page)).toHaveCount(0);
  await page.waitForTimeout(500);
  await expect(bar(page)).toHaveCount(0);
  await scroll(100_000);
  await expect(bar(page)).toBeVisible();
  await server.seed(1, () => "one more");
  await expect(page.getByText("one more")).toBeInViewport();
  await expect(bar(page)).toBeVisible();
});

test("the bar stays after a jump, for the next one", async ({ server, browser }) => {
  await server.seed(1, () => "the oldest one");
  await server.seed(60);
  const page = await server.device(browser);
  await menu(page, "the oldest one", "Pin");
  await page.locator(".scroller").evaluate((e) => e.scrollTo({ top: 0, behavior: "instant" }));
  await bar(page).click();
  await expect(page.locator("article").filter({ hasText: "the oldest one" })).toBeInViewport();
  await page.waitForTimeout(500);
  await expect(bar(page)).toBeVisible();
  // It doesn't cover the message it leads to.
  const [b, m] = await Promise.all([bar(page).boundingBox(), page.locator("article").filter({ hasText: "the oldest one" }).boundingBox()]);
  expect(m!.y).toBeGreaterThanOrEqual(b!.y + b!.height);
});
