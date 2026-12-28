import { expect, type Browser, type Page } from "@playwright/test";
import { shareKey } from "../src/lib/crypto";
import { distance, formatPlace, mapsLink, moved, parsePlace, readable, written } from "../src/lib/geo";
import { read, shift } from "../src/lib/map";
import type { Op } from "../src/lib/types";
import { CLOUD, type Server, test } from "./server";

const bubbles = (p: Page) => p.locator("article");
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
const text = (id: string, body: string) => ({ kind: "edit", id, body, quiet: true }) as Op;

/** The same cases are in the Android tests. */
test("locations are read strictly and noise is not a move", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  expect(parsePlace("geo:48.14861,17.10770;u=12")).toEqual({ lat: 48.14861, lon: 17.1077, acc: 12 });
  const live = "geo:-48.14861,-17.10770;u=5;live=1800000000000;at=1799999000000";
  expect(formatPlace(parsePlace(live)!)).toBe(live);
  expect(parsePlace("geo:0,0")).toEqual({ lat: 0, lon: 0, acc: null });
  for (const bad of ["geo:91,0", "geo:0,181", "geo:1,2;live=5", "geo:1,2 ", " geo:1,2", "geo:1,2\nhello", "see geo:1,2", "geo:NaN,1", "geo:1e5,1", "geo:1,2;u=-1", "geo:1,2;live=1800000000000", ""])
    expect(parsePlace(bad), bad).toBeNull();
  expect(mapsLink(parsePlace(live)!)).toBe("https://www.google.com/maps/search/?api=1&query=-48.14861,-17.10770");
  expect(readable("geo:1,2")).toBe("Location 1.00000, 2.00000");
  expect(readable("see geo:1,2")).toBe("see geo:1,2");

  const at = (lat: number, lon: number, acc: number) => ({ lat, lon, acc });
  expect(distance(at(48, 17, 1), at(48.001, 17, 1))).toBeCloseTo(111.2, 0);
  expect(distance(at(0, 179.9995, 1), at(0, -179.9995, 1))).toBeCloseTo(111.2, 0);
  expect(moved(at(48, 17, 5), at(48.0001, 17, 5))).toBe(true); // 11 m
  expect(moved(at(48, 17, 5), at(48.00008, 17, 5))).toBe(false); // 9 m
  expect(moved(at(48, 17, 5), at(48.0001, 17, 40))).toBe(false);

  expect(written("", text("a", "transcript"))).toBe("transcript");
  expect(written("mine", text("a", "transcript"))).toBe("mine");
  expect(written(live, text("a", "geo:1,2;live=1800000000000;at=1800000000000"))).toContain("geo:1,2");
  expect(written("geo:1,2", text("a", "geo:3,4"))).toBe("geo:1,2");
  expect(written("mine", { ...text("a", "new"), quiet: undefined })).toBe("new");
  expect(shareKey("07".repeat(32), "00000000-0000-7000-8000-000000000001")).toBe("ea20dc98c18f06c76d127cc118611012adbf6946b03d851ebd81a0110d8b9556");
});

test("a tile of the map is read, and a broken one can't hang it", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  const tile = new Uint8Array(Buffer.from(WATER, "hex"));
  expect(read(tile)).toEqual({
    water: [{ tags: {}, type: 3, lines: [[0, 0, 1024, 0, 1024, 1024, 0, 1024, 0, 0]] }],
    place: [{ tags: { class: "town", name: "Žilina" }, type: 1, lines: [[512, 256]] }],
  });
  for (let i = 0; i < tile.length; i++)
    for (const byte of [0, 127, 255]) {
      const broken = tile.with(i, byte);
      try {
        read(broken);
      } catch {}
    }
  expect(() => read(new Uint8Array([0xff]))).toThrow();
});

/** The same cases are in the Android tests. */
test("the pin is moved by pixels", ({ browserName }) => {
  test.skip(browserName !== "chromium", "runs without a browser, once is enough");
  const at = { lat: 48.14861, lon: 17.1077 };
  const near = shift(at, 100, 50, 13);
  expect(near.lon).toBeCloseTo(17.11199, 5);
  expect(near.lat).toBeCloseTo(48.14718, 5);
  const back = shift(near, -100, -50, 13);
  expect(back.lat).toBeCloseTo(at.lat, 9);
  expect(back.lon).toBeCloseTo(at.lon, 9);
  expect(shift({ lat: 0, lon: 179.9 }, 1024, 0, 2).lon).toBeCloseTo(-90.1, 9); // over the date line
  expect(shift(at, 0, -99_999, 0).lat).toBe(85);
});

/** Every device is at the same place, and there is no real map. */
async function device(server: Server, browser: Browser, here = { latitude: 48.14861, longitude: 17.1077, accuracy: 8 }) {
  const page = await server.device(browser, isolated);
  await prepare(page);
  await page.context().grantPermissions(["geolocation"]);
  await page.context().setGeolocation(here);
  const list = sent(page);
  await page.reload(); // so that it also hears the connection that was opened while signing in
  await page.getByLabel("Note", { exact: true }).waitFor();
  return Object.assign(page, { sent: list });
}
const tiles: string[] = [];
/** A tile with nothing but water and the name of a town. The same is in the Android tests. */
const WATER = "1a300a05776174657212121803220e0900001a804000008040ff3f000f1a05636c61737322070a05726976657228802078021a3d0a05706c616365120f1204000001011801220509802080101a05636c6173731a046e616d6522060a04746f776e22090a07c5bd696c696e612880207802";
/** With a service worker, WebKit's requests wouldn't get to prepare(), and the tests would load maps from the real server. */
const isolated = { serviceWorkers: "block" } as const;
const prepare = (page: Page) =>
  page.context().route("https://tiles.openfreemap.org/**", (r) => (tiles.push(r.request().url()), r.fulfill({ headers: { "Access-Control-Allow-Origin": "*" }, body: Buffer.from(WATER, "hex") })));

/** Positions that leave the device. */
function sent(page: Page) {
  const list: string[] = [];
  page.on("websocket", (ws) => ws.on("framesent", ({ payload }) => String(payload).startsWith('{"live"') && list.push(String(payload))));
  return list;
}

async function add(page: Page, button: string) {
  await page.getByRole("button", { name: "Add", exact: true }).click();
  await page.getByRole("menuitem", { name: "Location" }).click();
  await expect(page.getByText("Accurate to about 8 m")).toBeVisible();
  await page.getByRole("button", { name: button }).click();
}
async function menu(page: Page, item: string) {
  await bubbles(page).last().locator("strong").click({ button: "right" });
  await page.getByRole("menuitem", { name: item }).click();
}

test("a location is sent, shown on other devices and never readable on the server", async ({ server, browser }) => {
  const [a, b] = [await device(server, browser), await device(server, browser)];
  const requests: string[] = [];
  for (const p of [a, b]) p.on("request", (r) => r.url().includes("openfreemap") || requests.push(r.url() + (r.postData() ?? "")));
  await add(a, "Send this location");
  await expect(saved(a)).toHaveCount(1);
  await expect(bubbles(b)).toContainText("Accurate to about 8 m");
  await expect(bubbles(b).locator(".map canvas")).toBeVisible();
  await expect(bubbles(b)).not.toContainText("geo:");
  await bubbles(b).locator("strong").click({ button: "right" });
  await expect(b.getByRole("menuitem", { name: "Copy maps link" })).toBeVisible();
  await expect(b.getByRole("menuitem", { name: "Edit" })).toHaveCount(0);
  await b.keyboard.press("Escape");
  await b.getByRole("button", { name: "Search" }).click();
  await b.getByRole("searchbox").fill("location 48.148");
  await expect(b.locator(".results li")).toHaveCount(1);
  const seen = (CLOUD ? "" : server.disk().toString("latin1")) + requests.join("\n");
  for (const s of ["48.148", "17.107", "geo:"]) expect(seen).not.toContain(s);
});

test("the pin can be put somewhere else", async ({ server, browser }) => {
  const a = await device(server, browser);
  const map = a.getByRole("application");
  const place = async () => {
    const href = await bubbles(a).last().getByRole("link", { name: "Open in maps" }).last().getAttribute("href");
    const [, lat, lon] = /(-?\d+\.\d+),(-?\d+\.\d+)/.exec(decodeURIComponent(href!))!;
    return { lat: +lat, lon: +lon };
  };
  const open = async () => {
    await a.getByRole("button", { name: "Add", exact: true }).click();
    await a.getByRole("menuitem", { name: "Location" }).click();
    await expect(a.getByText("Accurate to about 8 m")).toBeVisible();
  };
  await open();
  const box = (await map.boundingBox())!;
  const [x, y] = [box.x + box.width / 2, box.y + box.height / 2];
  await a.mouse.move(x, y);
  await a.mouse.down();
  await a.mouse.move(x - 60, y - 30);
  await a.mouse.move(x - 100, y - 50);
  await a.mouse.up();
  await expect(a.getByText("You moved the pin")).toBeVisible();
  // The device moves too, and the pin stays.
  await a.context().setGeolocation({ latitude: 50, longitude: 20, accuracy: 8 });
  await a.getByRole("button", { name: "Send this location" }).click();
  await expect(saved(a)).toHaveCount(1);
  expect((await place()).lon).toBeCloseTo(17.11199, 4);
  expect((await place()).lat).toBeCloseTo(48.14718, 4);
  await expect(bubbles(a)).not.toContainText("Accurate");

  // Far away, with the wheel, a click and the keyboard. Then back, and the live location was never the pin.
  await open();
  await a.mouse.move(x, y);
  for (let i = 0; i < 10; i++) await a.mouse.wheel(0, 200);
  await a.mouse.click(x + 100, y);
  await map.press("ArrowLeft");
  await a.getByRole("button", { name: "Send this location" }).click();
  await expect(bubbles(a)).toHaveCount(2);
  expect((await place()).lon).toBeGreaterThan(20.5);
  await open();
  await map.press("ArrowUp");
  await a.getByRole("button", { name: "Put it back" }).click();
  await expect(a.getByText("Accurate to about 8 m")).toBeVisible();
  await map.press("ArrowUp");
  await a.getByRole("button", { name: "15 min" }).click();
  await expect(bubbles(a)).toHaveCount(3);
  expect(await place()).toEqual({ lat: 50, lon: 20 });
});

test("a live location leaves the device only while somebody looks", async ({ server, browser }) => {
  test.setTimeout(90_000);
  const a = await device(server, browser);
  await add(a, "1 hour");
  await expect(bubbles(a)).toContainText("1 h left");
  await expect(saved(a)).toHaveCount(1);
  await a.context().setGeolocation({ latitude: 48.15, longitude: 17.1077, accuracy: 8 });
  await a.waitForTimeout(12_000);
  expect(a.sent).toEqual([]);

  const b = await device(server, browser);
  await expect.poll(() => a.sent.length, { timeout: 15_000 }).toBeGreaterThan(0);
  expect(a.sent.join()).not.toMatch(/48\.1|geo:/);
  await expect(bubbles(b)).toContainText("just now");
  const link = () => bubbles(b).getByRole("link", { name: "Open in maps" }).last().getAttribute("href");
  await expect.poll(link, { timeout: 10_000 }).toContain("48.15"); // positions are at least 5 s apart
  // It moves, and the other device follows. It never sends its own place.
  await a.context().setGeolocation({ latitude: 48.16, longitude: 17.1077, accuracy: 8 });
  await expect.poll(link, { timeout: 20_000 }).toContain("48.16");
  const steps = new Set(a.sent.map((s) => s.length));
  expect(steps.size).toBe(1); // the length would tell something about the place
  expect(b.sent).toEqual([]);

  // Stopped on the other device. The last place that was sent stays, and nothing says "edited".
  await bubbles(b).getByRole("button", { name: "Stop" }).click();
  for (const p of [a, b]) {
    await expect(bubbles(p)).toContainText("Ended");
    await expect(bubbles(p)).not.toContainText("edited");
  }
  const before = a.sent.length;
  await expect.poll(() => a.evaluate(() => localStorage.getItem("live"))).toBeNull();
  await a.waitForTimeout(6000);
  expect(a.sent.length).toBe(before);
  await b.reload();
  await expect(bubbles(b)).toContainText("Ended");
  expect(await link()).toContain("48.16");
});

test("it goes on after a reload, and what nobody has seen is deleted at the end", async ({ server, browser }) => {
  test.setTimeout(60_000);
  const a = await device(server, browser);
  await add(a, "15 min");
  await expect(saved(a)).toHaveCount(1);
  await a.context().setGeolocation({ latitude: 48.17, longitude: 17.1077, accuracy: 8 });
  await a.reload();
  const link = () => bubbles(a).getByRole("link", { name: "Open in maps" }).last().getAttribute("href");
  await expect.poll(link, { timeout: 15_000 }).toContain("48.17");
  await menu(a, "Stop sharing");
  await expect(bubbles(a)).toContainText("Ended");
  expect(await link()).toContain("48.14861");
  expect(await a.evaluate(() => localStorage.getItem("live"))).toBeNull();
});

test("anyone with the link follows a live location until it ends", async ({ server, browser }) => {
  test.setTimeout(60_000);
  await server.pay();
  const a = await device(server, browser);
  await add(a, "1 hour");
  await expect(saved(a)).toHaveCount(1);
  await menu(a, "Public link");
  await a.getByRole("button", { name: "Create link" }).click();
  const url = await a.getByRole("textbox", { name: "Public link" }).inputValue();
  await a.getByRole("button", { name: "Close" }).click();
  expect(a.sent).toEqual([]);

  const guest = await (await browser.newContext(isolated)).newPage();
  await prepare(guest);
  await guest.goto(url);
  await expect(guest.getByText("Live location")).toBeVisible();
  await expect.poll(() => a.sent.length, { timeout: 15_000 }).toBeGreaterThan(0);
  const link = () => guest.getByRole("link", { name: "Open in maps" }).last().getAttribute("href");
  await a.context().setGeolocation({ latitude: 48.18, longitude: 17.1077, accuracy: 8 });
  await expect.poll(link, { timeout: 20_000 }).toContain("48.18");
  await menu(a, "Stop sharing");
  await expect(guest.getByRole("alert")).toContainText("has ended", { timeout: 15_000 });
  await expect(guest.locator(".map")).toHaveCount(0);
  // The link ends together with it.
  await expect.poll(async () => (await guest.request.get(url.replace("/s/", "/api/shared/").split("#")[0])).status()).toBe(404);
  await guest.reload();
  await expect(guest.getByRole("alert")).toContainText("doesn't work");
});

test("a link to a place opens it, and can be revoked in the settings", async ({ server, browser }) => {
  await server.pay();
  const a = await device(server, browser);
  await add(a, "Send this location");
  await expect(saved(a)).toHaveCount(1);
  await menu(a, "Public link");
  await a.getByRole("button", { name: "Create link" }).click();
  const url = await a.getByRole("textbox", { name: "Public link" }).inputValue();
  await a.getByRole("button", { name: "Close" }).click();
  const guest = await (await browser.newContext(isolated)).newPage();
  await prepare(guest);
  await guest.goto(url);
  await expect(guest.getByText("Accurate to about 8 m")).toBeVisible();
  await a.getByRole("button", { name: "Settings" }).click();
  await a.getByRole("button", { name: "Public links" }).click();
  await a.getByRole("button", { name: "Revoke the link to a location" }).click();
  await a.getByRole("button", { name: "Revoke", exact: true }).click();
  await expect(a.getByText("There are no public links")).toBeVisible();
  await guest.reload();
  await expect(guest.getByRole("alert")).toContainText("revoked");
});

test("maps wait for a tap when they should", async ({ server, browser }) => {
  const a = await device(server, browser);
  await a.getByRole("button", { name: "Settings" }).click();
  await a.getByRole("switch", { name: "Show maps right away" }).click();
  await a.getByRole("button", { name: "Close" }).click();
  tiles.length = 0;
  await add(a, "Send this location");
  await expect(saved(a)).toHaveCount(1);
  await a.reload();
  await expect(bubbles(a)).toContainText("Accurate to about 8 m");
  expect(tiles).toEqual([]);
  await expect(bubbles(a).locator(".town")).toHaveCSS("background-image", /map\.webp/);
  await bubbles(a).getByRole("button", { name: "Show map" }).click();
  const corner = () => bubbles(a).locator("canvas").evaluate((c: HTMLCanvasElement) => [...c.getContext("2d")!.getImageData(5, 5, 1, 1).data]);
  await expect.poll(corner).toEqual([0xa9, 0xd0, 0xe2, 255]); // water
  expect(tiles[0]).toMatch(/\/planet\/latest\/13\/\d+\/\d+\.pbf$/);
});

test("without permission it says what to do", async ({ server, browser }) => {
  const a = await server.device(browser);
  await a.getByRole("button", { name: "Add", exact: true }).click();
  await a.getByRole("menuitem", { name: "Location" }).click();
  await expect(a.getByRole("alert")).toContainText("isn't allowed to use your location");
  await expect(a.getByRole("button", { name: "Send this location" })).toHaveCount(0);
  await a.getByRole("button", { name: "Cancel" }).click();
  // The other choice of the menu still works.
  await a.getByRole("button", { name: "Add", exact: true }).click();
  const chooser = a.waitForEvent("filechooser");
  await a.getByRole("menuitem", { name: "Files" }).click();
  await (await chooser).setFiles({ name: "a.txt", mimeType: "text/plain", buffer: Buffer.from("a") });
  await expect(a.getByRole("button", { name: "Remove a.txt" })).toBeVisible();
});

test("the free plan shares for at most an hour", async ({ server, browser }) => {
  test.skip(!CLOUD, "only the cloud has plans");
  const a = await device(server, browser);
  await add(a, "8 hours");
  await expect(a.getByRole("heading", { name: "Plans" })).toBeVisible();
  await expect(a.getByText("On the free plan a live location lasts at most an hour")).toBeVisible();
  await expect(bubbles(a)).toHaveCount(0);
});

test("a place can be chosen on the map when the device can't be found", async ({ server, browser }) => {
  const page = await server.device(browser, isolated);
  await prepare(page);
  await page.addInitScript(() => (navigator.geolocation.watchPosition = (_, failed) => (failed!({ code: 2, PERMISSION_DENIED: 1 } as GeolocationPositionError), 1)));
  await page.reload();
  const open = async () => {
    await page.getByRole("button", { name: "Add", exact: true }).click();
    await page.getByRole("menuitem", { name: "Location" }).click();
    await expect(page.getByRole("alert")).toContainText("can't be found");
    await page.getByRole("button", { name: "Choose on the map" }).click();
  };
  const place = async () => {
    await page.getByRole("button", { name: "Send this location" }).click();
    const href = await bubbles(page).last().getByRole("link", { name: "Open in maps" }).last().getAttribute("href");
    return /(-?[\d.]+)(?:,|%2C)(-?[\d.]+)$/.exec(decodeURIComponent(href!))!.slice(1).map(Number);
  };
  await open();
  const map = page.getByRole("application");
  const box = (await map.boundingBox())!;
  const [x, y] = [box.x + box.width / 2, box.y + box.height / 2];
  // One level closer, where the world is 4096 pixels wide.
  await page.mouse.move(x, y);
  await page.mouse.wheel(0, -200);
  await page.mouse.down();
  await page.mouse.move(x - 156, y, { steps: 3 });
  await page.mouse.up();
  const start = await page.evaluate(() => -new Date().getTimezoneOffset() / 4);
  const [lat, lon] = await place();
  expect(lat).toBeCloseTo(30, 0);
  expect(lon).toBeCloseTo(start + (156 / 4096) * 360, 0);
  await expect(bubbles(page)).not.toContainText("Accurate");
  // The next one starts where the last one was.
  await open();
  await map.press("ArrowRight");
  const next = await place();
  expect(next[1] - lon).toBeCloseTo((20 / 1024 / 2 ** 13) * 360, 4);
});
