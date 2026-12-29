import { expect, type Browser, type Page } from "@playwright/test";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import table from "../src/lib/speech.json" with { type: "json" };
import { CLOUD, type Server, test } from "./server";

const bubbles = (p: Page) => p.locator("article");
const saved = (p: Page) => p.getByTitle("Saved", { exact: true });
const attach = (p: Page, name = "talk.wav") => p.locator('input[type="file"]').setInputFiles({ name, mimeType: "audio/wav", buffer: wav() });

/** Two seconds of silence. */
function wav() {
  const data = Buffer.alloc(44 + 32000);
  data.write("RIFF", 0), data.writeUInt32LE(data.length - 8, 4), data.write("WAVEfmt ", 8), data.writeUInt32LE(16, 16);
  data.writeUInt16LE(1, 20), data.writeUInt16LE(1, 22), data.writeUInt32LE(8000, 24), data.writeUInt32LE(16000, 28);
  data.writeUInt16LE(2, 32), data.writeUInt16LE(16, 34), data.write("data", 36), data.writeUInt32LE(32000, 40);
  return data;
}
async function send(page: Page) {
  await expect(page.locator("footer li")).toHaveCount(1);
  await page.getByRole("button", { name: "Save", exact: true }).click();
}
async function menu(page: Page, item: string) {
  await bubbles(page).last().click({ button: "right", position: { x: 5, y: 5 } });
  await page.getByRole("menuitem", { name: item }).click();
}
const settings = async (page: Page) => {
  await page.getByRole("button", { name: "Settings" }).click();
  await page.getByRole("button", { name: "Transcripts" }).click();
};

/** Everything is downloaded already, and the engine is one that has always heard `text`. It waits for `go()` when there is one. */
async function device(server: Server, browser: Browser, text: string, waits = false) {
  const page = await server.device(browser);
  await page.addInitScript(([text, waits]) => {
    const w = window as any;
    // Not through `w`: after a reload that would be the new page, and the old one may still ask something.
    const asked: object[] = (w.asked = []);
    const gate = waits ? new Promise<void>((r) => (w.go = r)) : Promise.resolve();
    w.Worker = class {
      onmessage?: (e: unknown) => void;
      constructor() { this.say({ type: "hello", relaxed: true }); }
      say(data: unknown) { setTimeout(() => this.onmessage?.({ data })); }
      terminate() { this.onmessage = undefined; }
      postMessage(m: any) {
        asked.push({ type: m.type, langs: m.langs, samples: m.pcm?.length });
        if (m.type === "init") this.say({ type: "ready" });
        if (m.type === "listen") void gate.then(() => this.say({ type: "lang", lang: text ? "sk" : "" }));
        if (m.type === "read") this.say({ type: "progress", part: 0.5 }), this.say({ type: "text", text });
      }
    };
  }, [text, waits] as const);
  await page.evaluate(async (hashes) => {
    localStorage.setItem("speech", '["sk"]');
    const db = await new Promise<IDBDatabase>((done) => {
      const req = indexedDB.open("speech", 1);
      req.onupgradeneeded = () => req.result.createObjectStore("files");
      req.onsuccess = () => done(req.result);
    });
    const t = db.transaction("files", "readwrite");
    for (const h of hashes) t.objectStore("files").put(new ArrayBuffer(8), h);
    await new Promise((done) => (t.oncomplete = done));
    db.close();
  }, [...Object.values(table.engine), ...table.models].map((s) => s.sha256));
  await page.reload();
  await page.getByLabel("Note", { exact: true }).waitFor();
  return page;
}
const asked = (page: Page) => page.evaluate(() => (window as any).asked);

test("an audio file becomes text that is saved, found and never readable on the server", async ({ server, browser }) => {
  const [a, b] = [await device(server, browser, "secret-words about the garden"), await server.device(browser)];
  const requests: string[] = [];
  a.on("request", (r) => requests.push(r.url() + (r.postData() ?? "")));
  await attach(a);
  await send(a);
  await expect(saved(a)).toHaveCount(1);
  expect(await asked(a)).toEqual([]); // only memos are transcribed by themselves
  await menu(a, "Transcribe");
  for (const p of [a, b]) await expect(bubbles(p)).toContainText("secret-words about the garden");
  await expect(bubbles(b)).not.toContainText("edited");
  const { langs, samples } = (await asked(a))[1];
  expect(langs).toEqual(["sk"]);
  expect(Math.abs(samples - 32000)).toBeLessThan(5); // 2 s, from 8000 a second
  await b.getByRole("button", { name: "Search" }).click();
  await b.getByRole("searchbox").fill("garden");
  await expect(b.locator(".results li")).toHaveCount(1);
  const seen = (CLOUD ? "" : server.disk().toString("latin1")) + requests.join("\n");
  expect(seen).not.toContain("secret-words");
  await bubbles(a).click({ button: "right", position: { x: 5, y: 5 } });
  await expect(a.getByRole("menuitem", { name: "Copy text" })).toBeVisible();
  await expect(a.getByRole("menuitem", { name: "Transcribe" })).toHaveCount(0);
});

test("what somebody writes meanwhile stays, and closing the app doesn't lose a transcript", async ({ server, browser }) => {
  const page = await device(server, browser, "heard", true);
  await attach(page);
  await send(page);
  await expect(saved(page)).toHaveCount(1);
  await menu(page, "Transcribe");
  await expect(bubbles(page)).toContainText("Transcribing…");
  await page.reload();
  await expect(bubbles(page)).toContainText("Transcribing…");
  await menu(page, "Add a caption");
  await page.getByLabel("Note", { exact: true }).fill("mine");
  await page.getByRole("button", { name: "Save changes" }).click();
  await expect(bubbles(page)).toContainText("mine");
  await page.evaluate(() => (window as any).go());
  await expect.poll(async () => (await asked(page)).length).toBe(3);
  await expect.poll(() => page.evaluate(() => localStorage.getItem("transcribe"))).toBe("[]");
  await expect(bubbles(page)).toContainText("mine");
  await expect(bubbles(page)).not.toContainText("heard");

  await attach(page, "second.wav");
  await send(page);
  await expect(saved(page)).toHaveCount(2);
  await page.reload(); // a new gate, closed
  await menu(page, "Transcribe");
  await menu(page, "Stop transcribing");
  await expect(bubbles(page).last()).not.toContainText("Transcribing…");
  await expect(page.getByText("couldn't be turned into text")).toHaveCount(0);
});

test("a memo is transcribed by itself where it was recorded", async ({ server, browser, browserName }) => {
  test.skip(browserName === "webkit", "can't record here");
  const [a, b] = [await device(server, browser, "buy milk"), await device(server, browser, "wrong device", true)];
  await a.evaluate(() => {
    MediaDevices.prototype.getUserMedia = async () => {
      const audio = new AudioContext();
      const tone = audio.createOscillator();
      const out = audio.createMediaStreamDestination();
      tone.connect(out);
      tone.start();
      return out.stream;
    };
  });
  await a.getByRole("button", { name: "Record a voice memo" }).click();
  await expect(a.locator("footer time")).toHaveText("0:01");
  await a.getByRole("button", { name: "Send recording" }).click();
  for (const p of [a, b]) await expect(bubbles(p)).toContainText("buy milk");
  expect((await asked(a))[1].samples).toBeGreaterThan(12_000); // about a second
  expect(await asked(b)).toEqual([]);
});

test("silence writes nothing and long transcripts are folded", async ({ server, browser }) => {
  const silent = await device(server, browser, "");
  await attach(silent);
  await send(silent);
  await expect(saved(silent)).toHaveCount(1);
  await menu(silent, "Transcribe");
  await expect(silent.getByText("Nobody seems to speak in it.")).toBeVisible();
  await expect(bubbles(silent)).not.toContainText("Transcribing…");

  const page = await device(server, browser, `${"many words ".repeat(80)}and the end`);
  await menu(page, "Transcribe");
  await expect(bubbles(page)).toContainText("many words");
  await expect(bubbles(page)).not.toContainText("and the end");
  await page.getByRole("button", { name: "Show all" }).click();
  await expect(bubbles(page)).toContainText("and the end");
});

test("a changed download is thrown away", async ({ server, browser }) => {
  const page = await server.device(browser, { serviceWorkers: "block" });
  let bad = true;
  await page.context().route(`${table.from}**`, (r) => {
    const file = Object.values(table.engine).find((s) => r.request().url().endsWith(s.path));
    return bad && file ? r.fulfill({ body: Buffer.alloc(file.size), headers: { "Access-Control-Allow-Origin": "*" } }) : r.abort();
  });
  await attach(page);
  await send(page);
  await expect(saved(page)).toHaveCount(1);
  await menu(page, "Transcribe"); // it's off, so this leads to the settings
  await page.getByLabel("Language that you speak").selectOption("Slovak");
  await page.getByRole("button", { name: "Download, 37 MB" }).click();
  await expect(page.getByRole("alert")).toContainText("was damaged and has been thrown away");
  bad = false;
  await page.getByRole("button", { name: "Download, 37 MB" }).click();
  await expect(page.getByRole("alert")).toContainText("The download has failed");
  expect(await page.evaluate(() => localStorage.getItem("speech"))).toBeNull();
});

/** SPEECH: a directory with the files from speech.json, and a recording speech.wav in Slovak with its words in speech.txt. */
test("the real engine understands a recording", async ({ server, browser }) => {
  const dir = process.env.SPEECH ?? "";
  test.skip(!existsSync(join(dir, "speech.wav")), "needs 40 MB of files");
  test.setTimeout(120_000);
  const page = await server.device(browser, { serviceWorkers: "block" });
  await page.context().route(`${table.from}**`, (r) => r.fulfill({ body: readFileSync(join(dir, r.request().url().split("/").at(-1)!)), headers: { "Access-Control-Allow-Origin": "*" } }));
  await settings(page);
  await page.getByLabel("Language that you speak").selectOption("Slovak");
  await page.getByRole("button", { name: "Download, 37 MB" }).click();
  await page.getByRole("button", { name: "Remove Slovak" }).waitFor({ timeout: 30_000 });
  await page.getByLabel("Another language that you speak").selectOption("Czech");
  await page.getByRole("button", { name: "Add", exact: true }).last().click(); // the same files
  await page.getByRole("button", { name: "Remove Czech" }).waitFor();
  await page.getByRole("button", { name: "Close" }).click();
  await page.locator('input[type="file"]').setInputFiles({ name: "speech.wav", mimeType: "audio/wav", buffer: readFileSync(join(dir, "speech.wav")) });
  await send(page);
  await expect(saved(page)).toHaveCount(1);
  await menu(page, "Transcribe");
  await expect(bubbles(page).getByText("Transcribing…")).toHaveCount(0, { timeout: 60_000 });
  const words = (s: string) => s.toLowerCase().match(/\p{L}+/gu) ?? [];
  const heard = new Set(words(await bubbles(page).innerText()));
  const said = words(readFileSync(join(dir, "speech.txt"), "utf8"));
  expect(said.filter((w) => heard.has(w)).length / said.length).toBeGreaterThan(0.8);

  await settings(page);
  for (const l of ["Czech", "Slovak"]) await page.getByRole("button", { name: `Remove ${l}` }).click();
  await page.getByLabel("Language that you speak").waitFor();
  const left = () => page.evaluate(() => new Promise((done) => { const r = indexedDB.open("speech"); r.onsuccess = () => { const q = r.result.transaction("files").objectStore("files").count(); q.onsuccess = () => done(q.result); }; }));
  await expect.poll(left).toBe(0);
});
