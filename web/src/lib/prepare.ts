import { rgbaToThumbHash } from "thumbhash";
import { uuid } from "./api";
import { newKey } from "./crypto";
import { shapes, transparent, type Prepared, type Shape } from "./media";
import { gtk, hold, invoke, nativeWebp, release } from "./platform";
import type { FileInfo } from "./types";
import { ui } from "./ui.svelte";
import { isAudio } from "./wave";

/* What happens to a file before it's sent, and to a picture before it's saved. Only loaded when there is one. */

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
  wmv: "video/x-ms-wmv",
  avi: "video/x-msvideo",
  mkv: "video/x-matroska",
  flv: "video/x-flv",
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
        if (moving.info.width) return { ...moving, kind: "gif", shapes: undefined };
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
      const video = await look(file, url);
      info.duration = Number.isFinite(video.seconds) ? video.seconds : null;
      as.thumb = await draw(video.picture, video.width, video.height, info);
      if (as.thumb.size > THUMB_LIMIT) as.thumb = null;
      if (video.silent) info.silent = true;
      Object.assign(as, { kind: "video", shapes: video.shapes });
    } else if (isAudio(info)) Object.assign(info, waveform ? { waveform } : await import("./measure").then((m) => m.measure(file)));
  } catch {
    // This browser can't show it. It is still saved, as a plain file.
    if (info.mime.startsWith("video/")) ui.say(`${info.name} can't be read here, so it is sent as a file`, 5000);
    info.width = info.height = null;
    as.thumb = null;
    delete as.kind;
    delete as.shapes;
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

interface Look {
  width: number;
  height: number;
  seconds: number;
  silent: boolean;
  picture: CanvasImageSource;
  shapes: Shape[];
}

async function look(file: File, url: string): Promise<Look> {
  // Not in one line with the import, otherwise a video that can't be read counts as a part of the app that didn't load.
  const { inspect } = await import("./video");
  const seen = await inspect(file).catch(() => null);
  if (seen) return seen;
  if (!gtk) {
    const picture = await firstFrame(url);
    return { width: picture.videoWidth, height: picture.videoHeight, seconds: picture.duration, silent: await isSilent(file).catch(() => false), picture, shapes: [] };
  }
  // Nothing in a browser reads a WMV, but the app does.
  const id = uuid();
  try {
    await hold(file, id);
    const { picture: src, duration, ...rest } = await invoke("look", { id });
    const picture = Object.assign(new Image(), { src });
    await picture.decode();
    return { ...rest, picture, seconds: duration, shapes: shapes(rest.width, rest.height, file.size, duration, true).map((s) => ({ ...s, native: true })) };
  } finally {
    release(id);
  }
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

/** A WebP as what it was before, or as what everything opens. */
export async function fromWebp(f: FileInfo, file: Blob): Promise<{ name: string; file: Blob }> {
  const same = { name: f.name, file };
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

