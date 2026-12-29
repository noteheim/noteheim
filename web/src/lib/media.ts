import { thumbHashToDataURL } from "thumbhash";
import type { Shrink } from "./shrink";
import type { FileInfo } from "./types";

export interface Prepared {
  file: File;
  thumb: Blob | null;
  info: FileInfo;
  /** What was compressed, or could have been. It can also be sent as it was, see `plain`. */
  kind?: "photo" | "gif";
}

/** People can do little with a WebP outside of a browser, so they get something else. */
export const forSaving = async (f: FileInfo, file: Blob) => (isVisual(f) && f.mime === "image/webp" ? (await import("./prepare")).fromWebp(f, file) : { name: f.name, file });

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

/** Photos that were compressed before sending have at most 5 megapixels, and those are quick to draw. */
const QUICK = 6e6;
/** A big photo as large as the screen, or null when it should be shown as it is. Other formats can move or be transparent. */
export async function forScreen(f: FileInfo, photo: Blob) {
  if (f.width! * f.height! <= QUICK || !/^image\/(jpeg|hei[cf])$/.test(f.mime)) return null;
  const worker = new Worker(new URL("./shrink.ts", import.meta.url), { type: "module" });
  const small = await new Promise<Blob | null>((resolve) => {
    worker.onmessage = (e) => resolve(e.data);
    worker.onerror = () => resolve(null);
    worker.postMessage({ photo, width: screen.width * devicePixelRatio, height: screen.height * devicePixelRatio } satisfies Shrink);
  });
  worker.terminate();
  return small;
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
