import { expect, type Browser } from "@playwright/test";
import { test, type Server } from "./server";

const systems = { linux: "X11; Linux x86_64", macos: "Macintosh; Intel Mac OS X 10_15_7", windows: "Windows NT 10.0; Win64; x64" };

/** The desktop app's page with a stand-in for its native part, signed in. */
async function desktop(server: Server, browser: Browser, ua: string, options = {}) {
  const page = await (await browser.newContext({ ...options, userAgent: `Mozilla/5.0 (${ua}) AppleWebKit/605.1.15 (KHTML, like Gecko)` })).newPage();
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
  await server.connect(page);
  await server.signIn(page);
  await page.getByLabel("Note", { exact: true }).waitFor();
  return page;
}

for (const [system, ua] of Object.entries(systems))
  test(`the desktop app on ${system} has the right window buttons`, async ({ server, browser }) => {
    const page = await desktop(server, browser, ua);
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

for (const system of ["linux", "macos"] as const)
  test(`plans on ${system} don't cover the window buttons`, async ({ server, browser }) => {
    const page = await desktop(server, browser, systems[system], { viewport: { width: 480, height: 400 } });
    await page.context().route("**/api/me", async (r) => r.fulfill({ json: { ...(await (await r.fetch()).json()), plan: "free" } }));
    await page.routeWebSocket("**/api/events?*", (ws) => {
      const real = ws.connectToServer();
      real.onMessage((m) => ws.send(`${m}`.replace('"me":{', '"me":{"plan":"free",')));
    });
    const plan = (id: string) => ({ id, name: id, price: "€10 a year", space: "20 GB", note: "", button: `Get ${id}` });
    const plans = { plans: ["free", "plus", "power"].map(plan), rows: [{ name: "Space", values: ["1 GB", "20 GB", "200 GB"] }], notes: [], small: "", links: "Links are a Plus feature." };
    await page.context().route("**/plans.json", (r) => r.fulfill({ json: plans }));
    await page.reload();
    await page.locator("input[type=file]").first().setInputFiles({ name: "a.txt", mimeType: "text/plain", buffer: Buffer.from("a") });
    await page.getByRole("button", { name: "Save", exact: true }).click();
    await page.locator("[data-file]", { hasText: "a.txt" }).dispatchEvent("contextmenu", { clientX: 50, clientY: 50, bubbles: true });
    await page.getByRole("menuitem", { name: "Public link" }).click();
    await expect(page.getByRole("heading", { name: /^plus/ })).toBeVisible();

    const dialog = (await page.getByRole("dialog", { name: "Plans" }).boundingBox())!;
    const header = (await page.locator("#app > header").boundingBox())!;
    expect(dialog.y).toBeGreaterThanOrEqual(header.y + header.height);
    expect(dialog.y + dialog.height).toBeLessThan(400);
    expect(dialog.x).toBeGreaterThan(0);
  });
