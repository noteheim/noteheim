import { expect } from "@playwright/test";
import { test } from "./server";

const systems = { linux: "X11; Linux x86_64", macos: "Macintosh; Intel Mac OS X 10_15_7", windows: "Windows NT 10.0; Win64; x64" };

for (const [system, ua] of Object.entries(systems))
  test(`the desktop app on ${system} has the right window buttons`, async ({ server, browser }) => {
    const page = await (await browser.newContext({ userAgent: `Mozilla/5.0 (${ua}) AppleWebKit/605.1.15 (KHTML, like Gecko)` })).newPage();
    await page.addInitScript(() => {
      const w = window as any;
      w.pressed = [];
      w.__BUTTONS__ = "close,unknown:appmenu,minimize,maximize";
      const button = (name: string) => async () => void w.pressed.push(name);
      w.__TAURI__ = {
        core: { invoke: async () => null },
        event: { listen: async () => () => {} },
        window: { getCurrentWindow: () => ({ close: button("close"), minimize: button("minimize"), toggleMaximize: button("maximize") }) },
      };
    });
    await page.goto(server.url);
    await page.getByLabel("Server address").fill(server.url);
    await page.getByRole("button", { name: "Continue" }).click();
    await server.signIn(page);
    await page.getByLabel("Note", { exact: true }).waitFor();

    await expect(page.locator("html")).toHaveClass({ linux: /\blinux\b/, macos: /\bmacos\b/, windows: /^(?!.*\b(linux|macos)\b)/ }[system]!);
    const logo = page.locator("header h1 img");
    await expect(logo).toBeVisible();
    const controls = page.locator(".window-controls button");
    if (system !== "linux") return void (await expect(controls).toHaveCount(0));
    await expect(controls).toHaveCount(3);
    for (const b of await controls.all()) await b.click();
    expect(await page.evaluate(() => (window as any).pressed)).toEqual(["close", "minimize", "maximize"]);
    const x = async (name: string) => (await page.getByRole("button", { name, exact: true }).boundingBox())!.x;
    expect(await x("Close window")).toBeLessThan(await x("Search"));
    expect(await x("Search")).toBeLessThan(await x("Minimize"));
    expect(await x("Close window")).toBeLessThan((await logo.boundingBox())!.x);
    expect((await logo.boundingBox())!.x).toBeLessThan(60);
  });
