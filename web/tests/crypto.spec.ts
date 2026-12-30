import { expect, test } from "@playwright/test";
import { createHash } from "node:crypto";
import { FRAME, Notes, openFile, openFrames, SEALED_FRAME, sealedSize, sealPart, unwrapKey, wrapKey } from "../src/lib/crypto";
import { fromPassword } from "../src/lib/password";
import { fold, matcher, matches, onlyLink, parse } from "../src/lib/text";

const key = "07".repeat(32);
const id = "00000000-0000-7000-8000-000000000001";
const data = Uint8Array.from({ length: 150_000 }, (_, i) => i % 251);
const sha256 = async (b: Blob) => createHash("sha256").update(new Uint8Array(await b.arrayBuffer())).digest("hex");

test.beforeEach(({ browserName }) => test.skip(browserName !== "chromium", "runs without a browser, once is enough"));

/** The same values are checked in server/src/seal.rs and in the Android tests. */
test("formats match the server and the Android app", async () => {
  const k = await fromPassword("00112233445566778899aabbccddeeff", " Me", "password1");
  expect(k.auth).toBe("3cd67768c8a005a40614344513667b554c7226eaceae78c3a82987aded4274c4");
  expect(unwrapKey(k.wrap, "dLpU/o5KHxF9OBGqTry9fPkznE5NzaQhvdR+luo6I8lxxFD6W1ti+l4v6yBA+vK7lyMGgtJfg/6W6w1T")).toBe(key);
  const note = "CyXmIsvqOfFkF5oQz30ZcnXZcNsW9IG4CNus2gfyC4EkGw7W6QCadindULPs9nIYOF/fubso9bkuvTi1yb3hd5LHoQ==";
  expect(new Notes(key).open(id, note)).toEqual({ body: "Žltý kôň 🐎", files: [] });
  const file = await sealPart(key, new Blob([data]), 0, 1e9);
  expect(file.size).toBe(sealedSize(data.length));
  expect(await sha256(file)).toBe("c74b51dc2e9c9501456dd003770d8dab3b8945c4c5717e387ad673d4b1b2ae53");
});

test("passwords work without WebAssembly", async () => {
  const wasm = globalThis.WebAssembly;
  delete (globalThis as any).WebAssembly;
  try {
    expect((await fromPassword("00112233445566778899aabbccddeeff", " Me", "password1")).auth).toBe("3cd67768c8a005a40614344513667b554c7226eaceae78c3a82987aded4274c4");
  } finally {
    globalThis.WebAssembly = wasm;
  }
});

test("anything changed by the server is refused", async () => {
  const notes = new Notes(key);
  const note = notes.seal(id, { body: "x" });
  expect(() => notes.open(id.replace("1", "2"), note)).toThrow(); // moved to another note
  expect(() => notes.open(id, `${note[0] === "A" ? "B" : "A"}${note.slice(1)}`)).toThrow();
  expect(() => new Notes("08".repeat(32)).open(id, note)).toThrow();
  expect(() => unwrapKey(new Uint8Array(32), wrapKey(new Uint8Array(32).fill(1), key))).toThrow();

  const sealed = await sealPart(key, new Blob([data]), 0, 1e9);
  const open = (b: Blob) => openFile(key, data.length, "a/b", b.stream());
  expect(await sha256(await open(sealed))).toBe(await sha256(new Blob([data])));
  const frame = 64 * 1024 + 16;
  await expect(open(sealed.slice(0, 2 * frame))).rejects.toThrow("not complete");
  await expect(open(new Blob([sealed.slice(frame, 2 * frame), sealed.slice(0, frame), sealed.slice(2 * frame)]))).rejects.toThrow();
});

test("a file can be read from the middle", async () => {
  const sealed = await sealPart(key, new Blob([data]), 0, 1e9);
  const parts: Uint8Array[] = [];
  for await (const part of openFrames(key, sealed.slice(SEALED_FRAME).stream(), 1)) parts.push(part);
  expect(Buffer.concat(parts).equals(data.subarray(FRAME))).toBe(true);
});

test("an upload that continues later sends the same bytes", async () => {
  const whole = await sealPart(key, new Blob([data]), 0, 1e9);
  const rest = await sealPart(key, new Blob([data]), 64 * 1024, 1e9);
  expect(await sha256(rest)).toBe(await sha256(whole.slice(64 * 1024 + 16)));
});

test("search ignores accents and matches the beginning of words", () => {
  expect(matcher("  zlt KO ")(fold("Žltý kôň"))).toBe(true);
  expect(matcher("fakt")(fold("text\nFaktúra 2026.pdf"))).toBe(true);
  expect(matcher("ltý")(fold("Žltý kôň"))).toBe(false);
  expect(matcher('"*()')(fold("anything"))).toBe(false);
});

test("search finds letters with a stroke, languages without spaces and emoji, and marks them", () => {
  const found = (text: string, query: string) => (matcher(query)(fold(text)) ? matches(text, query).map(([a, b]) => text.slice(a, b)) : null);
  expect(found("100 złoty", "zloty")).toEqual(["złoty"]);
  expect(found("Trip to Tromsø", "tromso")).toEqual(["Tromsø"]);
  expect(found("Đà Nẵng hotel", "da nang")).toEqual(["Đà", "Nẵng"]);
  expect(found("明天会议，会议室", "会议")).toEqual(["会议", "会议"]);
  expect(found("新しいiPhoneの箱", "iphone")).toEqual(["iPhone"]);
  expect(found("cake🎂 for Eva 🇸🇰", "🎂 eva 🇸🇰")).toEqual(["🎂", "Eva", "🇸🇰"]);
  expect(found("각", "가")).toEqual(["각"]);
  expect(found("no cake", "🎂")).toBe(null);
  expect(found("smartphone", "phone")).toBe(null);
});

test("only an address is a link", () => {
  const links = (body: string) => parse(body).flatMap((p) => (p.kind === "link" ? p.url : []));
  for (const text of ["awww...", "Awww...so cute", "www...", "ewww.no", "it starts with https://… or http://...", "(https://)"]) expect(links(text)).toEqual([]);
  expect(links("see (www.jam.example), https://a.b/x_(y).")).toEqual(["https://www.jam.example", "https://a.b/x_(y)"]);
  for (const text of ["“https://a.b/c”", "„https://a.b/c“", "»https://a.b/c«", "«https://a.b/c».", "‘https://a.b/c’", "[https://a.b/c]", "https://a.b/c…", "Https://a.b/c", "HTTPS://a.b/c"]) expect(links(text), text).toEqual(["https://a.b/c"]);
  expect(links("Www.jam.example https://a.b/?x[]=1&y[1]")).toEqual(["https://Www.jam.example", "https://a.b/?x[]=1&y[1]"]);
  expect(onlyLink("Https://a.b")).toBe("https://a.b");
});
