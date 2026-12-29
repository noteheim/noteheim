import { readdirSync, readFileSync } from "node:fs";
import { gunzipSync } from "node:zlib";
import { expect, type Browser, type Locator, type Page } from "@playwright/test";
import { type Server, test } from "./server";
import { Level } from "../src/lib/level";
import { vary } from "../src/lib/wave";

const bubbles = (p: Page) => p.locator("article");
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
const mic = (p: Page) => p.getByRole("button", { name: "Record a voice memo" });

function wavHead(data: Buffer) {
  data.write("RIFF", 0), data.writeUInt32LE(data.length - 8, 4), data.write("WAVEfmt ", 8), data.writeUInt32LE(16, 16);
  data.writeUInt16LE(1, 20), data.writeUInt16LE(1, 22), data.writeUInt32LE(8000, 24), data.writeUInt32LE(16000, 28);
  data.writeUInt16LE(2, 32), data.writeUInt16LE(16, 34), data.write("data", 36), data.writeUInt32LE(data.length - 44, 40);
}
/** A second of a tone, for WebKit. */
function wav() {
  const data = Buffer.alloc(44 + 16000);
  wavHead(data);
  for (let i = 0; i < 8000; i++) data.writeInt16LE(Math.round(8000 * Math.sin(i / 3)), 44 + i * 2);
  return data.toString("base64");
}

/** In WebKit on a Mac no sound plays and no AudioContext runs without working speakers, which a Mac with a closed lid doesn't have. */
const deaf = (b: Browser) => process.platform === "darwin" && b.browserType().name() === "webkit";

/** A device whose microphone hears a tone, `gain` makes it quiet. Playwright's WebKit has no microphone and can't record, unlike Safari. */
async function device(server: Server, browser: Browser, error = "", gain = 1) {
  const page = await server.device(browser);
  await page.evaluate(([error, wav, gain, deaf]) => {
    const Speakers = window.AudioContext;
    if (deaf) {
      window.MediaRecorder = undefined as any;
      // Hears half a second of the tone and stops there, so that its loudness can be read.
      window.AudioContext = class extends OfflineAudioContext {
        constructor() { super(1, 48000, 48000); }
        async resume() {}
        async close() {}
        createMediaStreamSource() {
          const tone = this.createOscillator();
          tone.start();
          void this.suspend(0.5);
          setTimeout(() => this.startRendering());
          return tone.connect(new GainNode(this, { gain }));
        }
      } as any;
    }
    window.MediaRecorder ??= class {
      static isTypeSupported = () => false;
      state = "inactive";
      mimeType = "audio/wav";
      start() { this.state = "recording"; }
      pause() { this.state = "paused"; }
      resume() { this.state = "recording"; }
      stop() {
        this.state = "inactive";
        const bytes = Uint8Array.from(atob(wav), (c) => c.charCodeAt(0));
        (this as any).ondataavailable({ data: new Blob([bytes], { type: "audio/wav" }) });
        setTimeout(() => (this as any).onstop?.());
      }
    } as any;
    MediaDevices.prototype.getUserMedia = async () => {
      if (error) throw new DOMException("", error);
      const audio = new Speakers();
      const tone = audio.createOscillator();
      const out = audio.createMediaStreamDestination();
      tone.connect(new GainNode(audio, { gain })).connect(out);
      tone.start();
      (window as any).stream = out.stream;
      return out.stream;
    };
  }, [error, wav(), gain, deaf(browser)] as const);
  return page;
}
/** Presses play and waits until it's heard. */
async function play(page: Page, name: string | RegExp) {
  const audio = page.locator("audio");
  const playing = audio.evaluate((x) => new Promise<void>((r) => x.addEventListener("playing", () => r(), { once: true })));
  await page.getByRole("button", { name }).click();
  await playing;
  if (!deaf(page.context().browser()!)) await expect.poll(() => audio.evaluate((x: HTMLAudioElement) => x.currentTime)).toBeGreaterThan(0.2);
}
const live = (p: Page) => p.evaluate(() => (window as any).stream.getTracks()[0].readyState === "live");

/** Presses the microphone and waits until it records. */
async function hold(page: Page) {
  const box = (await mic(page).boundingBox())!;
  const [x, y] = [box.x + box.width / 2, box.y + box.height / 2];
  await page.mouse.move(x, y);
  await page.mouse.down();
  await expect(page.getByText("Slide to cancel")).toBeVisible();
  await expect(page.locator("footer time")).toHaveText("0:01");
  return { x, y };
}

test("holding the microphone records a memo that plays on another device @phone", async ({ server, browser }) => {
  const [a, b] = [await device(server, browser), await server.device(browser)];
  await a.getByLabel("Note", { exact: true }).focus();
  await hold(a);
  // The keyboard of a phone stays open, but doesn't write anything.
  await expect(a.getByLabel("Note", { exact: true })).toBeFocused();
  await a.keyboard.type("x");
  await a.mouse.up();
  await expect(saved(a)).toHaveCount(1);
  expect(await live(a)).toBe(false);
  await expect(mic(a)).toBeVisible();

  await expect(bubbles(b)).toHaveCount(1);
  await expect(bubbles(b).locator(".time")).toHaveText("0:01");
  // It isn't a flat line.
  expect((await b.locator(".played").getAttribute("d"))!.split("M").length).toBe(49);
  expect(await b.locator(".played").getAttribute("d")).toContain("V26.0");
  await play(b, /^Play Voice memo/);
  expect(await b.locator("audio").evaluate((x: HTMLAudioElement) => x.error)).toBeNull();
  if (!deaf(browser)) await expect(b.getByRole("button", { name: /^Play Voice memo/ })).toBeVisible(); // it has ended
});

test("sliding left throws the memo away and sliding up lets the finger go @phone", async ({ server, browser }) => {
  const page = await device(server, browser);
  let { x, y } = await hold(page);
  await page.mouse.move(x - 150, y, { steps: 5 });
  await expect(mic(page)).toBeVisible();
  await page.mouse.up();
  expect(await live(page)).toBe(false);

  ({ x, y } = await hold(page));
  await page.mouse.move(x, y - 100, { steps: 5 });
  await page.mouse.up();
  const send = page.getByRole("button", { name: "Send recording" });
  await expect(send).toBeVisible();
  await page.getByRole("button", { name: "Pause recording" }).click();
  await expect(page.getByRole("status").filter({ hasText: "Paused" })).toBeAttached();
  await page.getByRole("button", { name: "Continue recording" }).click();
  await send.click();
  await expect(saved(page)).toHaveCount(1);
  await expect(bubbles(page)).toHaveCount(1);
});

test("a tap or the keyboard records without holding @phone", async ({ server, browser }) => {
  const page = await device(server, browser);
  await mic(page).click();
  await expect(page.locator("footer time")).toHaveText("0:01");
  await page.getByRole("button", { name: "Delete recording" }).click();
  await expect(mic(page)).toBeVisible();
  expect(await live(page)).toBe(false);
  await expect(bubbles(page)).toHaveCount(0);

  await mic(page).focus();
  await page.keyboard.press("Enter");
  await expect(page.locator("footer time")).toHaveText("0:01");
  await page.getByRole("button", { name: "Send recording" }).focus();
  await page.keyboard.press("Enter");
  await expect(saved(page)).toHaveCount(1);
});

test("an interrupted memo waits in the text field and a forbidden microphone is explained", async ({ server, browser }) => {
  const page = await device(server, browser);
  await mic(page).click();
  await expect(page.locator("footer time")).toHaveText("0:01");
  await page.evaluate(() => (window as any).stream.getTracks()[0].dispatchEvent(new Event("ended")));
  await expect(page.locator("footer li")).toContainText("Voice memo");
  await expect(bubbles(page)).toHaveCount(0);
  await page.getByLabel("Note", { exact: true }).fill("about the roof");
  await page.getByRole("button", { name: "Save", exact: true }).click();
  await expect(bubbles(page)).toContainText("about the roof");
  await expect(page.getByRole("button", { name: /^Play Voice memo/ })).toBeVisible();

  const denied = await device(server, browser, "NotAllowedError");
  await mic(denied).click();
  await expect(denied.getByText("isn't allowed to use the microphone")).toBeVisible();
  await expect(mic(denied)).toBeVisible();
});

/** Ten seconds: quiet, loud, silent. */
function sound(gain = 1) {
  const data = Buffer.alloc(44 + 160_000);
  wavHead(data);
  for (let i = 0; i < 80_000; i++) data.writeInt16LE(Math.round((i < 30_000 ? 2000 : i < 60_000 ? 20_000 : 0) * gain * Math.sin(i / 3)), 44 + i * 2);
  return data;
}
/** Of every bar, from 0 to 12. */
const heights = async (p: Page | Locator) => (await p.locator(".played").getAttribute("d"))!.split("M").slice(1).map((b) => Number(b.split("V")[1]) - 14);

test("a quiet sound has a waveform as high as a loud one", async ({ server, browser }) => {
  const page = await device(server, browser, "", 0.001);
  await mic(page).click();
  // Already while it's recorded.
  await expect(page.locator(".bar > svg path")).toHaveAttribute("d", /V26\.0/);
  await expect(page.locator("footer time")).toHaveText("0:01");
  await page.getByRole("button", { name: "Send recording" }).click();
  await expect(saved(page)).toHaveCount(1);
  expect(Math.max(...(await heights(page)))).toBeCloseTo(12, 0);
  await page.reload();

  for (const [i, gain] of [1, 0.0025].entries()) {
    await page.locator('input[type="file"]').setInputFiles({ name: "song.wav", mimeType: "audio/wav", buffer: sound(gain) });
    await expect(page.locator("footer li")).toHaveCount(1);
    await page.getByRole("button", { name: "Save", exact: true }).click();
    await expect(saved(page)).toHaveCount(i + 2);
  }
  const [loud, quiet] = await Promise.all([1, 2].map((i) => heights(bubbles(page).nth(i))));
  for (const i of [2, 25, 45]) expect(Math.abs(loud[i] - quiet[i])).toBeLessThan(0.5);
  expect(quiet[25]).toBeCloseTo(12, 0);
});

/** 20 minutes each, silent apart from a tone between 9:50 and 10:40. Too long to be decoded as a whole. */
test("a long sound has a waveform in every format", async ({ server, browser }) => {
  const page = await server.device(browser);
  const folder = new URL("long/", import.meta.url);
  for (const [i, file] of readdirSync(folder).entries()) {
    const name = file.replace(".gz", "");
    const mimeType = { m4a: "audio/mp4", mp3: "audio/mpeg" }[name.split(".")[1]] ?? `audio/${name.split(".")[1]}`;
    await page.locator('input[type="file"]').setInputFiles({ name, mimeType, buffer: gunzipSync(readFileSync(new URL(file, folder))) });
    await expect(page.locator("footer li")).toHaveCount(1);
    await page.getByRole("button", { name: "Save", exact: true }).click();
    await expect(saved(page)).toHaveCount(i + 1);
    const bars = await heights(bubbles(page).nth(i));
    for (const loud of [24, 25]) expect(bars[loud], name).toBeGreaterThan(11);
    for (const quiet of [2, 12, 22, 27, 38, 45]) expect(bars[quiet], name).toBeLessThan(2);
  }
});

/** The same numbers as in LogicTest.kt. Half a second of noise, then syllables, in decibels. */
test("speech is as loud from every microphone, and a knock or a fan changes nothing", () => {
  const amplified = (speech: number, noise: number, knock = 0) => {
    const level = new Level();
    let gain = 0;
    for (let i = 0; i < 200; i++) {
      const db = i === 4 || i === 5 ? knock || noise : i < 10 || i % 10 > 6 ? noise : speech - (i % 3) * 3;
      gain = 20 * Math.log10(level.next(10 ** (db / 10)));
    }
    return gain;
  };
  for (const [speech, noise, wanted] of [[-20, -60, 10], [-40, -65, 30], [-55, -80, 36], [-5, -50, -5], [-50, -50, 0]]) {
    expect(amplified(speech, noise)).toBeCloseTo(wanted, 0);
    expect(amplified(speech, noise, -3)).toBeCloseTo(amplified(speech, noise), 5);
  }
});

test("music doesn't look like a brick", () => {
  for (const [levels, wanted] of [[[0.9, 0.95, 1], [0.48, 0.7, 1]], [[0, 0.5, 1], [0, 0.5, 1]], [[1, 1, 1], [1, 1, 1]], [[0, 0, 0], [0, 0, 0]]])
    vary(levels).forEach((l, i) => expect(l).toBeCloseTo(wanted[i], 2));
});

test("an audio file shows how loud it is, and plays without that too", async ({ server, browser }) => {
  const [a, b] = [await server.device(browser), await server.device(browser)];
  const attach = async () => {
    await a.locator('input[type="file"]').setInputFiles({ name: "song.wav", mimeType: "audio/wav", buffer: sound() });
    await expect(a.locator("footer li")).toHaveCount(1);
    await a.getByRole("button", { name: "Save", exact: true }).click();
  };
  await attach();
  await expect(bubbles(b).locator(".time")).toHaveText("0:10 · 156 KB");
  await expect(bubbles(b)).toContainText("song.wav"); // it isn't a memo
  const [quiet, loud, silent] = [2, 25, 45].map(async (i) => (await heights(b))[i]);
  expect(await loud).toBeCloseTo(12, 0);
  expect(await quiet).toBeGreaterThan(2);
  expect(await quiet).toBeLessThan(6);
  expect(await silent).toBe(1);

  // A device that can't decode it.
  await a.evaluate(() => (window.OfflineAudioContext = class { constructor() { throw new Error(); } } as any));
  await bubbles(a).click({ button: "right", position: { x: 5, y: 5 } });
  await a.getByRole("menuitem", { name: "Delete" }).click();
  await a.getByRole("button", { name: "Delete", exact: true }).click();
  await expect(bubbles(b)).toHaveCount(0);
  await attach();
  await expect(bubbles(b)).toHaveCount(1);
  expect(Math.max(...(await heights(b)))).toBe(1);
  await play(b, "Play song.wav");
});

