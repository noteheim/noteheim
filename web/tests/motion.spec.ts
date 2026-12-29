import { expect, type Page } from "@playwright/test";
import { test } from "./server";

const settings = (p: Page) => p.getByRole("button", { name: "Settings" });
const open = (p: Page) => p.locator("dialog[open]");
async function write(p: Page, text: string) {
  await p.getByLabel("Note", { exact: true }).fill(text);
  await p.getByRole("button", { name: "Save", exact: true }).click();
}
async function erase(p: Page, text: string) {
  await p.locator("article", { hasText: text }).click({ button: "right" });
  await p.getByRole("menuitem", { name: "Delete" }).click();
  await p.getByRole("alertdialog").getByRole("button", { name: "Delete" }).click();
}

test("a dialog opened again while it closes stays open", async ({ server, browser }) => {
  const page = await server.device(browser);
  await settings(page).click();
  await expect(open(page)).toBeVisible();
  // Both in one go, so the first dialog is still fading out when the second one comes.
  await page.evaluate(async () => {
    document.querySelector("dialog[open]")!.dispatchEvent(new Event("cancel", { cancelable: true }));
    await new Promise(requestAnimationFrame);
    document.querySelector<HTMLButtonElement>('button[aria-label="Settings"]')!.click();
  });
  await expect(page.locator("dialog")).toHaveCount(1);
  await expect(open(page)).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(page.locator("dialog")).toHaveCount(0);
});

test("notes slide to their place, unless the system asks for less motion", async ({ server, browser }) => {
  for (const reducedMotion of ["no-preference", "reduce"] as const) {
    const page = await server.device(browser, { reducedMotion });
    for (const text of ["one", "two", "three"]) await write(page, `${text} ${reducedMotion}`);
    await expect(page.getByTitle("Saved", { exact: true }).last()).toBeVisible();
    await page.waitForTimeout(400);
    // The places the last note is drawn at on its way up, and the slides that got to their end. A slow computer may not
    // draw any place between the first and the last one.
    await page.evaluate((text) => {
      const w = window as any;
      const note = [...document.querySelectorAll("article")].find((a) => a.textContent!.includes(text))!;
      const top = () => note.getBoundingClientRect().top;
      w.tops = [top()];
      w.slides = [];
      note.animate = (...how) => {
        const slide = Element.prototype.animate.apply(note, how);
        slide.addEventListener("finish", () => w.slides.push(new DOMMatrix((how[0] as Keyframe[])[0].transform as string).f));
        return slide;
      };
      const step = () => (w.tops.push(top()), requestAnimationFrame(step));
      requestAnimationFrame(step);
    }, `three ${reducedMotion}`);
    await erase(page, `two ${reducedMotion}`);
    await expect(page.locator("article", { hasText: `two ${reducedMotion}` })).toHaveCount(0);
    await page.waitForTimeout(400);
    const { tops, slides }: { tops: number[]; slides: number[] } = await page.evaluate(() => ({ tops: (window as any).tops, slides: (window as any).slides }));
    expect(Math.abs(tops.at(-1)! - tops[0])).toBeGreaterThan(20);
    if (reducedMotion === "reduce") {
      expect(new Set(tops.map(Math.round)).size).toBe(2);
      expect(slides).toEqual([]);
    } else expect(slides.length).toBeGreaterThan(0);
  }
});

test("the button to the newest note tells that one came", async ({ server, browser }) => {
  await server.seed(80);
  const [a, b] = [await server.device(browser), await server.device(browser)];
  const jump = a.getByRole("button", { name: "Go to the newest message" });
  await expect(a.getByText("message 79.")).toBeVisible();
  await a.locator(".scroller").evaluate((l) => (l.scrollTop = -1200));
  await expect(jump).toBeVisible();
  await expect(jump).not.toHaveClass(/unseen/);
  await write(b, "news");
  await expect(jump).toHaveClass(/unseen/);
  await jump.click();
  // It hides at the bottom, where a role finds it no more.
  await expect(a.locator(".jump")).not.toHaveClass(/unseen/);
});
