import { sha256 } from "@noble/hashes/sha2.js";
import { bytesToHex } from "@noble/hashes/utils.js";
import { ApiError } from "./api";
import * as db from "./db";
import { loadFile, type Prepared } from "./media";
import { alone } from "./platform";
import table from "./speech.json";
import { store } from "./store.svelte";
import { amend, localFile } from "./sync";
import type { FileInfo } from "./types";
import { ui } from "./ui.svelte";
import { isMemo } from "./wave";

/**
 * Turns memos into text on this device, see public/speech.js. What it needs is not a part of the app: it's downloaded
 * when somebody picks a language, and checked against the hashes in speech.json, which the Android app also uses.
 * Languages in which the models get more than a fifth of the words wrong, or that nobody has measured, aren't there.
 */
interface Source {
  path: string;
  size: number;
  sha256: string;
}
interface Model extends Source {
  languages: Record<string, string>;
}
const models = table.models as unknown as Model[]; // TypeScript sees a different type in every line
export const languages = models
  .flatMap((model) => Object.entries(model.languages).map(([code, name]) => ({ code, name, model })))
  .sort((a, b) => a.name.localeCompare(b.name));
const modelOf = (code: string) => languages.find((l) => l.code === code)!.model;

interface Job {
  /** The note that gets the text. */
  id: string;
  file: FileInfo;
  /** Somebody waits for it. */
  asked: boolean;
  tries: number;
}
const read = <T>(key: string): T[] => JSON.parse(localStorage.getItem(key) ?? "[]");

class Speech {
  /** Transcripts are on when there are any. */
  langs = $state.raw(read<string>("speech").filter((c) => languages.some((l) => l.code === c)));
  /** How much of a download is done. */
  part = $state<number | null>(null);
  /** How much of a memo is done, by note. */
  working = $state<Record<string, number>>({});
}
export const speech = new Speech();

/* ---------- Downloads ---------- */

let opened: Promise<IDBDatabase> | undefined;
/** In a database of its own, because signing out clears the other one. Files are found by their hash. */
async function files<T>(mode: IDBTransactionMode, run: (s: IDBObjectStore) => IDBRequest<T>) {
  opened ??= new Promise((resolve, reject) => {
    const req = indexedDB.open("speech", 1);
    req.onupgradeneeded = () => req.result.createObjectStore("files");
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
  const t = (await opened).transaction("files", mode);
  const req = run(t.objectStore("files"));
  return new Promise<T>((resolve, reject) => {
    t.oncomplete = () => resolve(req.result);
    t.onerror = t.onabort = () => reject(t.error);
  });
}

async function download(s: Source, got: (bytes: number) => void) {
  const res = await fetch(table.from + s.path, { cache: "no-store", referrerPolicy: "no-referrer" }).catch(() => null);
  if (!res?.ok) throw new ApiError(0, "The download has failed. Please try again.");
  const bytes = new Uint8Array(s.size);
  const hash = sha256.create();
  const reader = res.body!.getReader();
  let at = 0;
  for (;;) {
    const { value, done } = await reader.read().catch(() => {
      throw new ApiError(0, "The download has failed. Please try again.");
    });
    if (done) break;
    if (at + value.length > s.size) break;
    bytes.set(value, at);
    hash.update(value);
    at += value.length;
    got(value.length);
  }
  if (at !== s.size || bytesToHex(hash.digest()) !== s.sha256) throw new ApiError(0, "The download was damaged and has been thrown away. Please try again.");
  await files("readwrite", (f) => f.put(bytes.buffer, s.sha256)).catch(() => {
    throw new ApiError(0, "There isn't enough space for it.");
  });
  return bytes.buffer;
}
/** After an update of the app or the browser it can be another file than the one that is here. */
const get = async (s: Source) => (await files<ArrayBuffer | undefined>("readonly", (f) => f.get(s.sha256)).catch(() => undefined)) ?? download(s, () => {});

const engine = (relaxed: boolean) => ({ ...table.engine, wasm: relaxed ? table.engine.relaxed : table.engine.wasm });

/** What a language would download. */
export function sizeOf(code: string) {
  const { wasm, lid, vad, para } = table.engine;
  const some = speech.langs.length ? [] : [wasm, lid, vad, para];
  const model = modelOf(code);
  return [...some, ...(speech.langs.some((l) => modelOf(l) === model) ? [] : [model])].reduce((sum, s) => sum + s.size, 0);
}

export async function addLanguage(code: string) {
  if (speech.part !== null) return;
  speech.part = 0;
  try {
    const w = new Engine();
    const { wasm, lid, vad, para } = engine((await w.ask()).relaxed);
    w.stop();
    const have = await files("readonly", (f) => f.getAllKeys());
    const missing = [wasm, lid, vad, para, modelOf(code)].filter((s) => !have.includes(s.sha256));
    const total = missing.reduce((sum, s) => sum + s.size, 0);
    let done = 0;
    for (const s of missing) await download(s, (bytes) => (speech.part = (done += bytes) / total));
    choose([...speech.langs, code]);
  } finally {
    speech.part = null;
  }
}

export async function removeLanguage(code: string) {
  choose(speech.langs.filter((l) => l !== code));
  const keep = speech.langs.length ? [...Object.values(table.engine), ...speech.langs.map(modelOf)].map((s) => s.sha256) : [];
  for (const key of await files("readonly", (f) => f.getAllKeys())) if (!keep.includes(key as string)) await files("readwrite", (f) => f.delete(key));
}

function choose(langs: string[]) {
  speech.langs = langs;
  localStorage.setItem("speech", JSON.stringify(langs));
}

/* ---------- Transcripts ---------- */

/** The worker, which answers one question at a time. */
class Engine {
  private worker = new Worker("/speech.js");
  stop = () => {};

  /** Without a question it waits for the first thing it says. */
  ask(question?: object, progress = (_: number) => {}, give: Transferable[] = []) {
    return new Promise<any>((resolve, reject) => {
      this.stop = () => (this.worker.terminate(), reject(new Error("stopped")));
      this.worker.onerror = (e) => reject(new Error(e.message));
      this.worker.onmessage = ({ data }) => {
        if (data.type === "error") reject(new Error(data.message));
        else if (data.type === "progress") progress(data.part);
        else resolve(data);
      };
      if (question) this.worker.postMessage(question, give);
    });
  }
}

/** One channel with 16,000 samples a second. */
async function sound(f: FileInfo) {
  const file = (await localFile(f.id))?.file ?? (await loadFile(f));
  // ponytail: all of it is in memory, about 230 MB for an hour. Decode it in pieces if somebody has longer ones.
  const audio = await new OfflineAudioContext(1, 1, 16000).decodeAudioData(await file.arrayBuffer());
  const pcm = audio.getChannelData(0).slice();
  for (let c = 1; c < audio.numberOfChannels; c++) audio.getChannelData(c).forEach((x, i) => (pcm[i] += x));
  if (audio.numberOfChannels > 1) for (let i = 0; i < pcm.length; i++) pcm[i] /= audio.numberOfChannels;
  return pcm;
}

let current: { id: string; engine: Engine } | null = null;

/** "" when nobody speaks. */
async function transcribe({ id, file }: Job) {
  const w = new Engine();
  current = { id, engine: w };
  try {
    const { wasm, lid, vad, para } = engine((await w.ask()).relaxed);
    await w.ask({ type: "init", wasm: await get(wasm), lid: await get(lid), vad: await get(vad), para: await get(para) });
    const pcm = await sound(file);
    const { lang } = await w.ask({ type: "listen", pcm, langs: speech.langs }, undefined, [pcm.buffer]);
    if (!lang) return "";
    return (await w.ask({ type: "read", lang, model: await get(modelOf(lang)) }, (part) => (speech.working[id] = part))).text as string;
  } finally {
    // Also because it needs a few hundred MB.
    w.stop();
    current = null;
  }
}

// Written down, because the text may not be ready when somebody closes the app.
const jobs = () => read<Job>("transcribe");
const keep = (list: Job[]) => localStorage.setItem("transcribe", JSON.stringify(list));
const drop = (id: string) => {
  keep(jobs().filter((j) => j.id !== id));
  delete speech.working[id];
};
const blank = async (id: string) => {
  const m = store.visible.find((m) => m.id === id) ?? (await db.getMessage(id));
  return !!m && !m.deleted && !m.body;
};

let running = false;
/** One after another, and in one tab only. Also when the app opens. */
export async function transcribeAll() {
  if (running || !speech.langs.length) return;
  running = true;
  for (const j of jobs()) speech.working[j.id] ??= 0;
  await alone("speech", async () => {
    for (let job: Job; (job = jobs()[0]); drop(job.id)) {
      // If it's too much for this device, it would end the app again and again.
      if (job.tries > 1 || !(await blank(job.id))) continue;
      keep(jobs().map((j) => (j.id === job.id ? { ...j, tries: j.tries + 1 } : j)));
      try {
        const text = await transcribe(job);
        if (text && (await blank(job.id))) amend(job.id, text);
        else if (!text && job.asked) ui.say("Nobody seems to speak in it.");
      } catch (e) {
        if ((e as Error).message === "stopped") continue;
        // Closing the page interrupts what it reads, even before it says so. Then it never gets further than this, and the memo's turn comes the next time.
        await new Promise((r) => setTimeout(r, 1000));
        console.warn("No transcript", e);
        ui.say(job.asked ? "It couldn't be turned into text." : "The memo couldn't be turned into text.");
      }
    }
  }).finally(() => (running = false));
  speech.working = {}; // the lock was with another tab, which may have done some of them
}

export function startTranscript(id: string, file: FileInfo, asked = true) {
  keep([...jobs().filter((j) => j.id !== id), { id, file, asked, tries: 0 }]);
  speech.working[id] = 0;
  void transcribeAll();
}

export function stopTranscript(id: string) {
  drop(id);
  if (current?.id === id) current.engine.stop();
}

/** A memo that was just recorded here. */
export function wrote(id: string | undefined, sent: Prepared[]) {
  const memo = sent.find((p) => isMemo(p.info));
  if (id && memo && speech.langs.length) startTranscript(id, memo.info, false);
}
