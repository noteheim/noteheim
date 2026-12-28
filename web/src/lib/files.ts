import { ApiError, fileUrl, isDesktop, thumbUrl, toError } from "./api";
import { openFile, openThumb } from "./crypto";
import { getUpload, setMeta } from "./db";
import { forSaving } from "./media";
import { download, gtk, invoke } from "./platform";
import { store } from "./store.svelte";
import type { FileInfo } from "./types";
import { ui } from "./ui.svelte";

/* Files of notes: getting, playing, opening and saving them. */

async function get(url: string) {
  const res = await fetch(url);
  if (!res.ok) throw await toError(res);
  return res;
}
/* Files that aren't on a server, or not yet, are read from this device. */
export const loadThumb = async (f: FileInfo) =>
  (await getUpload(f.id))?.thumb ?? openThumb(f.key, await (await get(thumbUrl(f.id))).blob());
export const loadFile = async (f: FileInfo, progress?: (part: number) => void) => {
  const file = (await getUpload(f.id))?.file;
  if (file) return file.slice(0, file.size, f.mime);
  const res = await get(fileUrl(f.id)).catch((e) => {
    if (e instanceof ApiError && e.status === 410) store.markRemoved([f.id]);
    throw e;
  });
  return openFile(f.key, f.size, f.mime, res.body!, progress);
};

/** Types a viewer can open. Everything else is only saved, so a click never starts a program. */
export const canOpen = (f: FileInfo) => /^(text|image|video|audio)\/|^application\/pdf$/.test(f.mime);

/** What the desktop app needs to download and decrypt a file by itself. */
const source = (f: FileInfo) => ({ url: fileUrl(f.id), key: f.key, size: f.size, mime: f.mime, name: f.name });

const failed = (f: FileInfo) =>
  ui.say(store.removed.has(f.id) ? `${f.name} was removed to make space` : store.local ? `${f.name} couldn't be opened or saved` : `${f.name} couldn't be downloaded`);

/** Without a server there is nothing to download, only this page has the file. It also converts a WebP before saving it. */
async function native(command: "save_file" | "open_file", f: FileInfo) {
  const saves = command === "save_file";
  if (!store.local && !(saves && f.mime === "image/webp")) return invoke(command, { file: source(f) });
  // ponytail: the whole file goes through memory. Send it in pieces if someone keeps files too big for that.
  const whole = await loadFile(f);
  const { name, file } = saves ? await forSaving(f, whole) : { name: f.name, file: whole };
  return invoke("local_file", await file.arrayBuffer(), { headers: { name: encodeURIComponent(name), open: String(!saves) } });
}

/**
 * An address that decrypts while it downloads, so a video starts at once and can be skipped through. Null where nothing
 * can do that: without a server, on plain http:// there is no service worker, and WebKitGTK plays only from the network or from memory.
 */
function streamUrl(f: FileInfo): string | null {
  if (store.local) return null;
  if (isDesktop) return gtk ? null : (window as any).__TAURI__.core.convertFileSrc(JSON.stringify(source(f)), "stream");
  if (!navigator.serviceWorker?.controller) return null;
  // The service worker finds the key here. In the address it would end up in the browser's history.
  void setMeta(`file:${f.id}`, { key: f.key, size: f.size, mime: f.mime, name: f.name });
  return fileUrl(f.id);
}

/** Bigger ones are not downloaded a second time just to find out that the browser can't play them. */
const RETRY_LIMIT = 200 * 1024 * 1024;

/** For <video> and <audio>. `here`: the file isn't on the server yet. */
export const play = (f: FileInfo, here = false) => (el: HTMLMediaElement) => {
  let url = "";
  let gone = false;
  const whole = () => loadFile(f).then((b) => void (gone || (el.src = url = URL.createObjectURL(b))), () => {});
  const stream = here ? null : streamUrl(f);
  if (stream) {
    el.addEventListener("error", () => gone || f.size > RETRY_LIMIT || void whole(), { once: true });
    el.src = stream;
  } else void whole();
  return () => {
    gone = true;
    el.removeAttribute("src");
    URL.revokeObjectURL(url);
  };
};

/** Shows the progress in the message. */
async function fetchWhole(f: FileInfo) {
  store.progress[f.id] = 0;
  try {
    return await loadFile(f, (part) => (store.progress[f.id] = part));
  } finally {
    delete store.progress[f.id];
  }
}

export async function save(f: FileInfo) {
  if (isDesktop) return native("save_file", f).catch(() => failed(f));
  try {
    // ponytail: the whole file goes through the browser's blob storage. Stream it with the service worker if someone
    // saves files too big for that, Safari can't do it though.
    const { name, file } = await forSaving(f, await fetchWhole(f));
    download(name, file);
  } catch {
    failed(f);
  }
}

export async function open(f: FileInfo) {
  if (!canOpen(f)) return save(f);
  if (isDesktop) return native("open_file", f).catch(() => failed(f));
  const stream = streamUrl(f);
  if (stream) return void window.open(stream, "_blank", "noopener");
  // Opened during the click, otherwise the browser blocks it.
  const tab = window.open("", "_blank");
  try {
    const blob = await fetchWhole(f);
    // This tab counts as a part of the app. A page or a drawing with a script in it could read the notes, so it is shown as text.
    const safe = /^(image\/(?!svg)|video\/|audio\/|application\/pdf$)/i.test(f.mime) ? f.mime : "text/plain;charset=utf-8";
    const url = URL.createObjectURL(blob.slice(0, blob.size, safe));
    if (tab) tab.location.href = url;
    setTimeout(() => URL.revokeObjectURL(url), 60_000);
  } catch {
    tab?.close();
    failed(f);
  }
}

export async function copyImage(f: FileInfo) {
  const png = async () => {
    const img = await createImageBitmap(await loadFile(f));
    const c = document.createElement("canvas");
    c.width = img.width;
    c.height = img.height;
    c.getContext("2d")!.drawImage(img, 0, 0);
    return new Promise<Blob>((r) => c.toBlob((b) => r(b!), "image/png"));
  };
  if (gtk) return invoke("copy_image", await (await png()).arrayBuffer());
  // Safari only allows this when the promise is handed over during the click.
  await navigator.clipboard.write([new ClipboardItem({ "image/png": png() })]);
}
