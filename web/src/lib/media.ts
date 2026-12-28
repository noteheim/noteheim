import { rgbaToThumbHash, thumbHashToDataURL } from "thumbhash";
import { ApiError, fileUrl, thumbUrl, toError, uuid } from "./api";
import { newKey, openFile, openThumb } from "./crypto";
import { getUpload } from "./db";
import { nativeWebp } from "./platform";
import { store } from "./store.svelte";
import type { FileInfo } from "./types";
import { isAudio, measure } from "./wave";

export interface Prepared {
  file: File;
  thumb: Blob | null;
  info: FileInfo;
  /** What was compressed, or could have been. It can also be sent as it was, see `plain`. */
  kind?: "photo" | "gif";
}

const THUMB = 960;
const PHOTO = 2560;
/** The server takes 512 KB, with a little for the encryption. */
const THUMB_LIMIT = 500_000;
/** Everything can open these, so nothing is gained when the compressed one isn't smaller. */
const COMMON = /^image\/(png|jpeg|webp)$/;

/** Browsers don't know every extension, and some report nothing for files from other apps. */
const TYPES: Record<string, string> = {
  apk: "application/vnd.android.package-archive",
  md: "text/markdown",
  webp: "image/webp",
  heic: "image/heic",
};

const describe = (file: File): FileInfo => ({
  id: uuid(),
  name: file.name || `file.${file.type.split("/")[1] ?? "bin"}`,
  mime: file.type || TYPES[file.name.split(".").pop()!.toLowerCase()] || "application/octet-stream",
  size: file.size,
  width: null,
  height: null,
  duration: null,
  thumbhash: null,
  has_thumb: false,
  key: newKey(),
});

/** Every byte stays. Without a width it's a file and not a picture, in older apps too. */
export const plain = (file: File): Prepared => ({ file, thumb: null, info: describe(file) });

export const renamed = (name: string, mime: string) => `${name.replace(/\.[^.]*$/, "")}.${mime.split("/")[1].replace("jpeg", "jpg")}`;

/** Compresses photos, measures an image, video or sound and makes the thumbnail here, because the server can't see what is in a file. */
export async function prepare(file: File, waveform?: string): Promise<Prepared> {
  const info = describe(file);
  const as: Prepared = { file, thumb: null, info };
  const url = URL.createObjectURL(file);
  try {
    if (info.mime === "image/gif") {
      as.kind = "gif";
      const video = await import("./gif").then((m) => m.toVideo(file)).catch(() => null);
      if (video instanceof File) {
        const moving = await prepare(video);
        if (moving.info.width) return { ...moving, kind: "gif" };
      } else if (video === "still") as.kind = "photo";
    }
    if (info.mime.startsWith("image/") && info.mime !== "image/svg+xml") {
      const img = new Image();
      img.src = url;
      await img.decode();
      as.thumb = await draw(img, img.naturalWidth, img.naturalHeight, info);
      // Animations keep moving, so they stay as they are.
      if (as.kind === "gif" || (await animated(file))) as.thumb = null;
      else {
        as.kind = "photo";
        await compress(as, img);
      }
      if (as.thumb && as.thumb.size > Math.min(as.file.size, THUMB_LIMIT)) as.thumb = null;
    } else if (info.mime.startsWith("video/")) {
      const video = await firstFrame(url);
      info.duration = Number.isFinite(video.duration) ? video.duration : null;
      as.thumb = await draw(video, video.videoWidth, video.videoHeight, info);
      if (as.thumb.size > THUMB_LIMIT) as.thumb = null;
      if (await isSilent(file).catch(() => false)) info.silent = true;
    } else if (isAudio(info)) Object.assign(info, waveform ? { waveform } : await measure(file));
  } catch {
    // This browser can't show it. It is still saved, as a plain file.
    info.width = info.height = null;
    as.thumb = null;
    delete as.kind;
  } finally {
    URL.revokeObjectURL(url);
  }
  info.has_thumb = !!as.thumb;
  return as;
}

/** Changes nothing when that wouldn't make it smaller. */
async function compress(p: Prepared, img: HTMLImageElement) {
  const { info, file } = p;
  const { c } = canvas(img, info.width!, info.height!, PHOTO);
  const small = await encode(c, transparent(info.thumbhash));
  if (small.size >= file.size && COMMON.test(info.mime)) return;
  p.file = new File([small], renamed(info.name, small.type), { type: small.type });
  Object.assign(info, { name: p.file.name, mime: small.type, size: small.size, width: c.width, height: c.height });
}

function firstFrame(url: string) {
  return new Promise<HTMLVideoElement>((resolve, reject) => {
    const v = document.createElement("video");
    const timer = setTimeout(() => reject(new Error("timeout")), 8000);
    v.muted = v.playsInline = true;
    v.preload = "auto";
    v.onloadeddata = () => (v.currentTime = Math.min(0.1, v.duration / 2 || 0));
    v.onseeked = () => (clearTimeout(timer), v.videoWidth ? resolve(v) : reject(new Error("no picture")));
    v.onerror = () => (clearTimeout(timer), reject(new Error("can't decode")));
    v.src = url;
    v.load(); // iOS doesn't start without it
  });
}

function canvas(source: CanvasImageSource, w: number, h: number, max: number) {
  const scale = Math.min(1, max / Math.max(w, h));
  const c = document.createElement("canvas");
  c.width = Math.max(1, Math.round(w * scale));
  c.height = Math.max(1, Math.round(h * scale));
  const ctx = c.getContext("2d")!;
  ctx.imageSmoothingQuality = "high";
  ctx.drawImage(source, 0, 0, c.width, c.height);
  return { c, ctx };
}

async function draw(source: CanvasImageSource, w: number, h: number, info: FileInfo) {
  if (!w || !h) throw new Error("no size");
  info.width = w;
  info.height = h;
  const tiny = canvas(source, w, h, 100);
  const pixels = tiny.ctx.getImageData(0, 0, tiny.c.width, tiny.c.height);
  info.thumbhash = btoa(String.fromCharCode(...rgbaToThumbHash(pixels.width, pixels.height, pixels.data)));
  return encode(canvas(source, w, h, THUMB).c, transparent(info.thumbhash));
}

export const toBlob = (c: HTMLCanvasElement, type: string, quality?: number) =>
  new Promise<Blob>((resolve, reject) => c.toBlob((b) => (b ? resolve(b) : reject(new Error("the canvas is too big"))), type, quality));

let webp: Promise<boolean> | undefined;
/** Safari can't write WebP and returns PNG instead. A single pixel finds out, because a PNG of a photo takes seconds on a phone. */
const writesWebp = () => (webp ??= toBlob(Object.assign(document.createElement("canvas"), { width: 1, height: 1 }), "image/webp").then((b) => b.type === "image/webp", () => false));

/** WebP, or the smallest that this browser can write. JPEG would make everything transparent black. */
async function encode(c: HTMLCanvasElement, clear: boolean) {
  if (await writesWebp()) return toBlob(c, "image/webp", 0.8);
  return (await nativeWebp(c, 0.8)) ?? toBlob(c, clear ? "image/png" : "image/jpeg", 0.8);
}

/** What the parts of a PNG or WebP are called. */
async function* parts(file: Blob) {
  const read = async (at: number) => new DataView(await file.slice(at, at + 12).arrayBuffer());
  const name = (v: DataView, at: number) => String.fromCharCode(...[0, 1, 2, 3].map((i) => v.getUint8(at + i)));
  const start = await read(0);
  if (start.byteLength < 12) return;
  const png = name(start, 0) === "\x89PNG";
  if (!png && !(name(start, 0) === "RIFF" && name(start, 8) === "WEBP")) return void (yield name(start, 8)); // AVIF has its kind there
  for (let at = png ? 8 : 12; at + 12 <= file.size; ) {
    const v = await read(at);
    yield name(v, png ? 4 : 0);
    const size = png ? v.getUint32(0) : v.getUint32(4, true);
    at += png ? size + 12 : size + 8 + (size % 2);
  }
}

async function animated(file: Blob) {
  for await (const part of parts(file)) {
    if (/^(ANIM|ANMF|acTL|avis)$/.test(part)) return true;
    if (/^(VP8.|IDAT)$/.test(part) && part !== "VP8X") return false;
  }
  return false;
}

/** Whether a video has no sound track, as the list of its tracks says. False when it isn't known. */
export async function isSilent(file: Blob) {
  const read = async (from: number, size: number) => new Uint8Array(await file.slice(from, from + size).arrayBuffer());
  const text = (b: Uint8Array) => new TextDecoder("latin1").decode(b);
  const start = await read(0, 256 * 1024);
  // WebM has it near the start, with the names of the codecs.
  if (text(start).startsWith("\x1a\x45\xdf\xa3")) return /V_[A-Z]/.test(text(start)) && !/A_[A-Z]/.test(text(start));
  // MP4 and MOV have it in one box, often the last one.
  for (let at = 0; at + 8 <= file.size; ) {
    const head = await read(at, 16);
    const v = new DataView(head.buffer);
    const size = v.getUint32(0) === 1 ? Number(v.getBigUint64(8)) : v.getUint32(0) || file.size - at;
    if (size < 8) return false;
    if (text(head.subarray(4, 8)) === "moov") {
      const tracks = [...text(await read(at, size)).matchAll(/hdlr[^]{8}(soun|vide)/g)].map((m) => m[1]);
      return tracks.includes("vide") && !tracks.includes("soun");
    }
    at += size;
  }
  return false;
}

/** The PNG of a picture that has lost quality before would only be several times larger. */
async function isLossy(file: Blob) {
  for await (const part of parts(file)) if (/^VP8[ L]$/.test(part)) return part === "VP8 ";
  return false;
}

/** People can do little with a WebP outside of a browser, so they get what it was before, or what everything opens. */
export async function forSaving(f: FileInfo, file: Blob): Promise<{ name: string; file: Blob }> {
  const same = { name: f.name, file };
  if (!isVisual(f) || f.mime !== "image/webp") return same;
  try {
    const clear = transparent(f.thumbhash);
    if ((await animated(file)) || (clear && (await isLossy(file)))) return same;
    const img = await createImageBitmap(file);
    const type = clear ? "image/png" : "image/jpeg";
    const converted = await toBlob(canvas(img, img.width, img.height, Infinity).c, type, 0.92);
    return { name: renamed(f.name, type), file: converted };
  } catch {
    return same;
  }
}

async function download(url: string) {
  const res = await fetch(url);
  if (!res.ok) throw await toError(res);
  return res;
}
/* Files that aren't on a server, or not yet, are read from this device. */
export const loadThumb = async (f: FileInfo) =>
  (await getUpload(f.id))?.thumb ?? openThumb(f.key, await (await download(thumbUrl(f.id))).blob());
export const loadFile = async (f: FileInfo, progress?: (part: number) => void, url = fileUrl(f.id)) => {
  const file = (await getUpload(f.id))?.file;
  if (file) return file.slice(0, file.size, f.mime);
  const res = await download(url).catch((e) => {
    if (e instanceof ApiError && e.status === 410) store.markRemoved([f.id]);
    throw e;
  });
  return openFile(f.key, f.size, f.mime, res.body!, progress);
};

/** Whether something can be seen through the picture. The hash has a bit for it. */
export function transparent(hash: string | null) {
  try {
    return !!hash && atob(hash).charCodeAt(2) > 127;
  } catch {
    return false;
  }
}

const blurs = new Map<string, string>();
/** The tiny blurred preview that fills the space until the picture arrives. A transparent one has none, it would stay visible behind it. */
export function blur(hash: string | null) {
  if (!hash || transparent(hash)) return "";
  let url = blurs.get(hash);
  if (url === undefined) {
    try {
      url = thumbHashToDataURL(Uint8Array.from(atob(hash), (c) => c.charCodeAt(0)));
    } catch {
      url = "";
    }
    blurs.set(hash, url);
  }
  return url;
}

export const isVisual = (f: FileInfo) => !!f.width && !!f.height && /^(image|video)\//.test(f.mime);
export const isVideo = (f: FileInfo) => f.mime.startsWith("video/");
/** Moves in the chat without a tap, like a GIF. Not a big one, that could be expensive on mobile data. */
export const movesAlone = (f: FileInfo) => !!f.silent && isVideo(f) && f.size <= 20e6 && !matchMedia("(prefers-reduced-motion: reduce)").matches;

export function formatSize(bytes: number) {
  const units = ["B", "KB", "MB", "GB", "TB"];
  const i = Math.min(units.length - 1, Math.floor(Math.log2(Math.max(bytes, 1)) / 10));
  const n = bytes / 1024 ** i;
  return `${n < 10 && i ? n.toFixed(1) : Math.round(n)} ${units[i]}`;
}

/** "1 GB", and not "1.0 GB" like a file that happens to be that big. */
export const formatSpace = (bytes: number) => `${+(bytes / 1024 ** 3).toFixed(1)} GB`;

export function formatDuration(seconds: number) {
  const s = Math.round(seconds);
  const mm = Math.floor(s / 60) % 60;
  const ss = String(s % 60).padStart(2, "0");
  return s >= 3600 ? `${Math.floor(s / 3600)}:${String(mm).padStart(2, "0")}:${ss}` : `${mm}:${ss}`;
}
