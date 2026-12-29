import { expect, type Browser, type Page } from "@playwright/test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { cropped, dragged, NONE, toPicture, turned, type Box, type Edits } from "../src/lib/edit";
import { test, type Server } from "./server";

const sample = (name: string) => readFileSync(join(import.meta.dirname, "pictures", name));
const save = (p: Page) => p.getByRole("button", { name: "Save", exact: true }).click();
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
const removes = (p: Page) => p.getByRole("button", { name: /^Remove / });
const compress = (p: Page) => p.getByRole("checkbox", { name: "Compress images" });

async function attach(p: Page, ...names: string[]) {
  const before = await removes(p).count();
  const mimeType = (n: string) => ({ gif: "image/gif", png: "image/png", webp: "image/webp", webm: "video/webm" })[n.split(".")[1]]!;
  await p.locator('input[type="file"]').setInputFiles(names.map((name) => ({ name, mimeType: mimeType(name), buffer: sample(name) })));
  await expect(removes(p)).toHaveCount(before + names.length);
}

/** A photo made in the page: red on the left, blue on the right, and noise so that it isn't tiny. Returns its size. */
async function photo(p: Page, width: number, height: number, type = "image/jpeg") {
  const handle = await p.evaluateHandle(async ([w, h, type]) => {
    const c = Object.assign(document.createElement("canvas"), { width: w as number, height: h as number });
    const x = c.getContext("2d")!;
    for (const [i, color] of ["#e02020", "#2020e0"].entries()) (x.fillStyle = color), x.fillRect((i * c.width) / 2, 0, c.width / 2, c.height);
    for (let j = 0; j < 20_000; j++) (x.fillStyle = `rgb(255 255 255 / ${(j % 7) / 60})`), x.fillRect((j * 7919) % c.width, (j * 104729) % c.height, 7, 7);
    const data = new DataTransfer();
    data.items.add(new File([await new Promise<Blob>((r) => c.toBlob((b) => r(b!), type as string, 0.98))], `photo.${(type as string).split("/")[1]}`, { type: type as string }));
    document.querySelector("textarea")!.dispatchEvent(new ClipboardEvent("paste", { clipboardData: data, bubbles: true, cancelable: true }));
    return data.files[0];
  }, [width, height, type]);
  await expect(removes(p)).toHaveCount(1);
  return Buffer.from(await handle.evaluate(async (f) => [...new Uint8Array(await f.arrayBuffer())]));
}

async function downloaded(p: Page, click: () => Promise<void>) {
  const [download] = await Promise.all([p.waitForEvent("download"), click()]);
  return { name: download.suggestedFilename(), bytes: readFileSync(await download.path()) };
}
/** Opens the last picture and saves it. */
async function fromViewer(p: Page) {
  await p.getByRole("button", { name: /^Open / }).last().click();
  const file = await downloaded(p, () => p.getByRole("button", { name: "Save file" }).click());
  await p.keyboard.press("Escape");
  return file;
}
const isJpeg = (b: Buffer) => b.subarray(0, 3).toString("hex") === "ffd8ff";
const isPng = (b: Buffer) => b.subarray(1, 4).toString() === "PNG";
/** The size and some colors of an image, as this browser sees it. */
const look = (p: Page, bytes: Buffer, at: [number, number][] = []) =>
  p.evaluate(async ([all, at]) => {
    const img = await createImageBitmap(new Blob([new Uint8Array(all)]));
    const c = Object.assign(document.createElement("canvas"), { width: img.width, height: img.height });
    const x = c.getContext("2d")!;
    x.drawImage(img, 0, 0);
    return { width: img.width, height: img.height, colors: at.map(([a, b]) => [...x.getImageData(Math.floor(a * (img.width - 1)), Math.floor(b * (img.height - 1)), 1, 1).data]) };
  }, [[...bytes], at] as const);
const isRed = ([r, , b]: number[]) => r - b > 80;
const isBlue = ([r, , b]: number[]) => b - r > 80;

test("photos are compressed, or sent as files @phone", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  const original = await photo(a, 3000, 2000);
  await expect(compress(a)).toBeChecked();
  await expect(a.locator(".compress")).toContainText("instead of");
  await save(a);
  await expect(a.getByRole("dialog")).toHaveCount(0); // nobody has asked for the editor
  await expect(b.getByRole("button", { name: /^Open photo\.(webp|jpg)$/ })).toBeVisible();
  const small = await fromViewer(b);
  expect(small.name).toBe("photo.jpg");
  expect(isJpeg(small.bytes)).toBe(true);
  expect(await look(b, small.bytes)).toMatchObject({ width: 2560, height: 1707 });

  await photo(a, 3000, 2000);
  await compress(a).uncheck();
  await expect(a.locator("footer li")).toContainText("photo.jpeg");
  await save(a);
  await expect(b.locator("article .file")).toContainText("photo.jpeg");
  const whole = await downloaded(b, () => b.getByRole("button", { name: "Save photo.jpeg" }).click());
  expect(whole.name).toBe("photo.jpeg");
  expect(whole.bytes.equals(original)).toBe(true);

  // Only this once.
  await photo(a, 300, 200);
  await expect(compress(a)).toBeChecked();
});

test("a small picture that the server didn't take is sent again", async ({ server, browser }) => {
  const a = await server.device(browser, { serviceWorkers: "block" });
  const answers: number[] = [];
  await a.route("**/api/files/*/thumb", (r) => (answers.push(1) === 1 ? r.fulfill({ status: 503, body: "" }) : r.continue()));
  await photo(a, 3000, 2000);
  await save(a);
  await expect.poll(() => answers.length).toBe(2);
});

test("nothing is behind a transparent picture", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  await attach(a, "clear.png", "clear-lossy.webp", "clear-lossless.webp", "moving.webp");
  await expect(a.locator("footer li img").first()).toHaveCSS("background-image", "none");
  await save(a);
  const pictures = b.locator(".album button");
  await expect(pictures).toHaveCount(4);
  for (const i of [0, 1, 2]) await expect(pictures.nth(i)).toHaveCSS("background-image", "none");
  await expect(pictures.nth(3)).toHaveCSS("background-image", /data:image/);

  await pictures.first().click();
  const full = b.getByRole("dialog").locator('img[src^="blob:"]');
  await expect(full).toHaveCSS("background-image", /^none, repeating-conic-gradient/);
  await b.keyboard.press("Escape");

  const files = [];
  for (const i of [0, 1, 2, 3]) {
    await pictures.nth(i).click();
    files.push(await downloaded(b, () => b.getByRole("button", { name: "Save file" }).click()));
    await b.keyboard.press("Escape");
  }
  const [png, lossy, lossless, moving] = files;
  for (const f of [png, lossy, lossless]) expect((await look(b, f.bytes, [[0, 0], [0.5, 0.5]])).colors.map((c) => c[3])).toEqual([0, 255]);
  // Already lossy, so a PNG would only be bigger.
  expect(lossy.name).toBe("clear-lossy.webp");
  expect(lossy.bytes.equals(sample("clear-lossy.webp"))).toBe(true);
  expect(lossless.name).toBe("clear-lossless.png");
  expect(isPng(lossless.bytes)).toBe(true);
  expect(moving.name).toBe("moving.webp");
  expect(moving.bytes.equals(sample("moving.webp"))).toBe(true);
});

test("a public link gives a JPEG instead of a WebP", async ({ server, browser }) => {
  const page = await server.device(browser);
  await server.pay();
  await photo(page, 600, 400);
  await save(page);
  await expect(saved(page)).toHaveCount(1);
  await page.locator(".album button").dispatchEvent("contextmenu", { clientX: 50, clientY: 50, bubbles: true });
  await page.getByRole("menuitem", { name: "Public link" }).click();
  const dialog = page.getByRole("dialog", { name: "Public link" });
  await dialog.getByRole("button", { name: "Create link" }).click();
  const visitor = await (await browser.newContext()).newPage();
  await visitor.goto(await dialog.getByRole("textbox").inputValue());
  const file = await downloaded(visitor, () => visitor.getByRole("button", { name: "Download" }).click());
  expect(file.name).toBe("photo.jpg");
  expect(isJpeg(file.bytes)).toBe(true);
});

const playing = (p: Page, name: string) => p.getByRole("button", { name: `Open ${name}` }).locator("video").evaluateAll((all) => all.some((v) => !(v as HTMLVideoElement).paused && (v as HTMLVideoElement).currentTime > 0));

test("a video without sound plays by itself", async ({ server, browser }) => {
  const [a, b, calm] = [await server.device(browser), await server.device(browser), await server.device(browser, { reducedMotion: "reduce" })];
  await attach(a, "silent.webm", "sound.webm");
  await expect(compress(a)).toHaveCount(0);
  await save(a);
  await expect(b.locator(".album button")).toHaveCount(2);
  await expect.poll(() => playing(b, "silent.webm")).toBe(true);
  await expect(b.getByRole("button", { name: "Open silent.webm" }).locator("video")).toHaveJSProperty("loop", true);
  await expect(b.getByRole("button", { name: "Open sound.webm" }).locator("video")).toHaveCount(0);
  await expect(calm.locator(".album button")).toHaveCount(2);
  await expect(calm.locator("article video")).toHaveCount(0);
});

async function writesH264(p: Page) {
  return p.evaluate(async () => "VideoEncoder" in window && !!(await VideoEncoder.isConfigSupported({ codec: "avc1.42001f", width: 160, height: 120 }).catch(() => null))?.supported);
}

test("a GIF becomes a video, unless it can't or shouldn't", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  const can = await writesH264(a);
  await attach(a, "clear.gif", "moving.gif");
  await save(a);
  await expect(b.locator(".album button")).toHaveCount(2);
  await expect(b.getByRole("button", { name: "Open clear.gif" })).toBeVisible();
  if (can) {
    await expect.poll(() => playing(b, "moving.mp4")).toBe(true);
    const video = b.getByRole("button", { name: "Open moving.mp4" }).locator("video");
    expect(await video.evaluate((v: HTMLVideoElement) => [v.videoWidth, v.videoHeight, Math.round(v.duration * 10)])).toEqual([160, 120, 15]);
    const file = await fromViewer(b);
    expect(file.name).toBe("moving.mp4");
    expect(file.bytes.length).toBeLessThan(sample("moving.gif").length);
  } else await expect(b.getByRole("button", { name: "Open moving.gif" })).toBeVisible();

  await attach(a, "moving.gif");
  await compress(a).uncheck();
  await save(a);
  const file = await downloaded(b, () => b.getByRole("button", { name: "Save moving.gif" }).click());
  expect(file.bytes.equals(sample("moving.gif"))).toBe(true);
  test.info().annotations.push({ type: "H.264", description: can ? "tested" : "this browser can't write it" });
});

async function editing(server: Server, browser: Browser) {
  const page = await server.device(browser);
  await photo(page, 900, 600);
  await page.getByRole("button", { name: /^Edit photo/ }).click();
  const editor = page.getByRole("dialog", { name: "Edit photo" });
  await expect(editor.getByRole("button", { name: "Move the crop" })).toBeVisible();
  return { page, editor, done: async () => (await editor.getByRole("button", { name: "Done" }).click(), await expect(editor).toHaveCount(0), await expect(removes(page)).toHaveCount(1)) };
}
async function drag(p: Page, from: [number, number], to: [number, number]) {
  await p.mouse.move(...from);
  await p.mouse.down();
  await p.mouse.move((from[0] + to[0]) / 2, (from[1] + to[1]) / 2);
  await p.mouse.move(...to);
  await p.mouse.up();
}

test("a photo can be cropped, turned, painted and written on @phone", async ({ server, browser }) => {
  const { page, editor, done } = await editing(server, browser);
  // The left half, which is red, and then it stands.
  const box = (await editor.getByRole("button", { name: "Move the crop" }).boundingBox())!;
  const [x, y] = [box.x + box.width - 2, box.y + box.height / 2];
  await drag(page, [x, y], [x - box.width / 2, y]);
  await editor.getByRole("button", { name: "Rotate" }).click();
  await done();
  await save(page);
  await expect(saved(page)).toHaveCount(1);
  let { bytes } = await fromViewer(page);
  const turned = await look(page, bytes, [[0.03, 0.03], [0.97, 0.03], [0.03, 0.9], [0.97, 0.9]]);
  expect(turned.width).toBe(600);
  expect(Math.abs(turned.height - 450)).toBeLessThan(8);
  for (const c of turned.colors) expect(isRed(c)).toBe(true);

  await photo(page, 900, 600);
  await page.getByRole("button", { name: /^Edit photo/ }).click();
  await editor.getByRole("button", { name: "Brush" }).click();
  await editor.getByRole("radio", { name: "Green" }).click();
  const canvas = (await editor.locator("canvas").boundingBox())!;
  /** The text field takes some space from the photo, so it moves a little before it's tapped. */
  const write = async () => {
    await editor.getByRole("button", { name: "Text", exact: true }).click();
    await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
    await page.mouse.click(middle[0], middle[1] - 40);
  };
  const middle: [number, number] = [canvas.x + canvas.width / 2, canvas.y + canvas.height / 2];
  await drag(page, [middle[0] - 60, middle[1]], [middle[0] + 60, middle[1]]);
  await write();
  await expect(editor.getByRole("textbox", { name: "Text" })).toBeFocused();
  await page.keyboard.type("███");
  await done();

  // It goes on with the same, and one step back takes away the whole text.
  await page.getByRole("button", { name: /^Edit photo/ }).click();
  await expect(editor.getByRole("button", { name: "Move the crop" })).toBeVisible();
  await expect(editor.getByRole("button", { name: "Undo" })).toBeDisabled();
  await write();
  await expect(editor.getByRole("textbox", { name: "Text" })).toHaveValue("███");
  await editor.getByRole("textbox", { name: "Text" }).fill("");
  await done();
  await compress(page).uncheck(); // the changes are in the file too
  await save(page);
  await expect(saved(page)).toHaveCount(2);
  ({ bytes } = await downloaded(page, () => page.getByRole("button", { name: "Save photo.jpg" }).click()));
  const painted = await look(page, bytes, [[0.5, 0.5], [0.02, 0.5], [0.98, 0.5]]);
  expect(painted).toMatchObject({ width: 900, height: 600 });
  expect(painted.colors[0][1]).toBeGreaterThan(130);
  expect(isRed(painted.colors[1]) && isBlue(painted.colors[2])).toBe(true);
});

test("a tilted photo has no empty corners, and discarding asks first", async ({ server, browser }) => {
  const { page, editor, done } = await editing(server, browser);
  await editor.getByRole("slider", { name: "Straighten" }).fill("20");
  await editor.getByRole("button", { name: "Cancel" }).click();
  await page.getByRole("alertdialog").getByRole("button", { name: "Cancel" }).click();
  await expect(editor).toBeVisible();
  await done();
  await save(page);
  await expect(saved(page)).toHaveCount(1);
  const { bytes } = await fromViewer(page);
  const { colors } = await look(page, bytes, [[0, 0], [1, 0], [0, 1], [1, 1]]);
  for (const c of colors) expect(isRed(c) || isBlue(c)).toBe(true);
});

test("the crop never leaves the picture", () => {
  const p = { width: 900, height: 600 };
  const outside: object[] = [];
  const inside = (e: Edits, { x, y, w, h }: Box) => {
    const corners = [[x, y], [x + w, y], [x, y + h], [x + w, y + h]].map(([a, b]) => toPicture(p, e, a, b));
    if (!(w > 0 && h > 0 && corners.every(([a, b]) => a > -0.01 && b > -0.01 && a < 900.01 && b < 600.01))) outside.push({ e, corners });
  };
  let n = 1;
  const random = () => (n = (n * 48271) % 2147483647) / 2147483647 - 0.5;
  for (let i = 0; i < 500; i++) {
    let e: Edits = { ...NONE, turns: i % 4, tilt: random() * 90 };
    for (let j = 0; j < 8; j++) {
      const edges = [Math.round(random() * 3), Math.round(random() * 3)].map((v) => Math.max(-1, Math.min(1, v))) as [number, number];
      const from = cropped(p, e);
      const crop = dragged(p, e, from, edges, random() * 2000, random() * 2000, Math.min(20, from.w, from.h));
      inside(e, crop);
      e = { ...e, crop };
      if (j % 3 === 0) e = turned(e);
      inside(e, cropped(p, e));
      if (j % 3 === 1) e = { ...e, tilt: random() * 90 };
      inside(e, cropped(p, e));
    }
  }
  expect(outside).toEqual([]);
  expect(cropped(p, NONE)).toEqual({ x: -450, y: -300, w: 900, h: 600 });
});
