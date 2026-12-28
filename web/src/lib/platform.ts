import { ui } from "./ui.svelte";
import { fileUrl, isDesktop } from "./api";
import { setMeta } from "./db";
import { mapsLink, type Place } from "./geo";
import { forSaving, loadFile } from "./media";
import { store } from "./store.svelte";
import type { FileInfo, Preview } from "./types";

/** The few things a browser tab and the desktop app do differently. */
const invoke = (command: string, args?: object, options?: object): Promise<any> => (window as any).__TAURI__.core.invoke(command, args, options);

/** Whose look the desktop app takes on, see shell.css. */
export const shell = !isDesktop ? "" : /Mac/.test(navigator.userAgent) ? "macos" : /Linux/.test(navigator.userAgent) ? "linux" : "";

export const isTouch = matchMedia("(pointer: coarse)").matches;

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

/** The desktop app can write WebP where its webview can't, on a Mac. Null in a browser. */
export async function nativeWebp(c: HTMLCanvasElement, quality: number): Promise<Blob | null> {
  if (!isDesktop) return null;
  const { data } = c.getContext("2d")!.getImageData(0, 0, c.width, c.height);
  const headers = { width: String(c.width), height: String(c.height), quality: String(quality * 100) };
  const webp: ArrayBuffer | null = await invoke("encode_webp", data.buffer, { headers }).catch(() => null);
  return webp?.byteLength ? new Blob([webp], { type: "image/webp" }) : null;
}

/**
 * An address that decrypts while it downloads, so a video starts at once and can be skipped through. Null where nothing
 * can do that: without a server, on plain http:// there is no service worker, and WebKitGTK plays only from the network or from memory.
 */
function streamUrl(f: FileInfo): string | null {
  if (store.local) return null;
  if (isDesktop) return /Linux/.test(navigator.userAgent) ? null : (window as any).__TAURI__.core.convertFileSrc(JSON.stringify(source(f)), "stream");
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
    const url = URL.createObjectURL(file);
    const a = document.createElement("a");
    a.href = url;
    a.download = name;
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 60_000);
  } catch {
    failed(f);
  }
}

/** The same for a text that isn't a file yet. */
export async function saveText(name: string, text: string) {
  if (isDesktop) return invoke("local_file", new TextEncoder().encode(text), { headers: { name: encodeURIComponent(name), open: "false" } }).catch(() => ui.say(`${name} couldn't be saved`));
  const a = document.createElement("a");
  a.href = URL.createObjectURL(new Blob([text], { type: "text/markdown;charset=utf-8" }));
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 60_000);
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

/** In one tab at a time, the others wait for their turn. Without HTTPS browsers can't do that. */
export const alone = async (name: string, f: () => Promise<void>): Promise<void> => (navigator.locks ? navigator.locks.request(name, f) : f());

/* ---------- Location ---------- */

const LOST = "Your location can't be found. It may help to go outside or to turn on Wi-Fi.";
type Fix = { lat: number; lon: number; acc: number };

/** Follows where this device is, until the returned function is called. `denied`: it won't get better by waiting. */
export function locate(found: (f: Fix) => void, failed: (text: string, denied: boolean) => void): () => void {
  const refused = `Noteheim isn't allowed to use your location. You can change it in the ${isDesktop ? "privacy settings of this computer" : "browser's settings for this page"}.`;
  if (shell === "macos") {
    // The webview on a Mac has no location, so the app asks the system.
    let [seconds, last] = [0, -Infinity];
    const timer = setInterval(async () => {
      if (++seconds - last < 10) return;
      try {
        found(await invoke("locate", { on: true }));
        last = seconds;
      } catch (e) {
        if (e === "denied") (stop(), failed(refused, true));
        else if (seconds % 20 === 0) failed(LOST, false);
      }
    }, 1000);
    const stop = () => (clearInterval(timer), void invoke("locate", { on: false }).catch(() => {}));
    return stop;
  }
  if (!isSecureContext || !navigator.geolocation) {
    const text = isSecureContext ? "This browser can't find your location." : "Browsers find your location only on https:// addresses. Open Noteheim with HTTPS or use one of the apps.";
    queueMicrotask(() => failed(text, true));
    return () => {};
  }
  const id = navigator.geolocation.watchPosition(
    ({ coords: c }) => found({ lat: c.latitude, lon: c.longitude, acc: c.accuracy }),
    (e) => (e.code === e.PERMISSION_DENIED ? failed(refused, true) : failed(LOST, false)),
    { enableHighAccuracy: true, maximumAge: 5000, timeout: 30_000 },
  );
  return () => navigator.geolocation.clearWatch(id);
}

/** Apple's maps on Apple's devices, whatever is there on Android, and a page elsewhere. */
export function mapsUrl(p: Place) {
  const at = `${p.lat.toFixed(5)},${p.lon.toFixed(5)}`;
  if (/iPhone|iPad|Mac/.test(navigator.userAgent)) return `https://maps.apple.com/?ll=${at}&q=${at}`;
  return /Android/.test(navigator.userAgent) ? `geo:${at}?q=${at}` : mapsLink(p);
}

export function openLink(e: MouseEvent, url: string) {
  if (!isDesktop) return;
  e.preventDefault();
  void invoke("open_link", { url });
}

/** Opens a page of the website. The address comes later, but a browser only allows a new tab during the click. True when there was none. */
export async function openTab(address: () => Promise<string | undefined>) {
  const tab = isDesktop ? null : window.open("", "_blank");
  if (tab) tab.opener = null;
  try {
    const url = await address();
    if (!url) tab?.close();
    else if (isDesktop) await invoke("open_link", { url });
    else (tab ?? window).location.href = url;
    return !url;
  } catch (e) {
    tab?.close();
    throw e;
  }
}

/** Null when the page has no title. Throws when it can't be reached. Browsers don't let a page read other sites. */
export const fetchPreview: ((url: string) => Promise<Preview | null>) | null = isDesktop ? (url) => invoke("preview", { url }) : null;

/** Shows a reminder. Pressing it opens the note. */
export async function notify(id: string, text: string) {
  if (isDesktop) return invoke("notify", { id, text });
  if ("Notification" in window && Notification.permission === "granted") {
    const worker = await navigator.serviceWorker?.getRegistration();
    // Open tabs ring together, and the same tag makes it one notification.
    if (worker) return worker.showNotification("Reminder", { body: text, tag: id, icon: "/icon-192.png" });
  }
  ui.say(`Reminder: ${text}`, 60_000);
}

/** Has to be called during a click. */
export const askToNotify = () => void (!isDesktop && "Notification" in window && Notification.permission === "default" && Notification.requestPermission());

/** A reminder was pressed. */
export function onReminder(open: (id: string) => void) {
  if (isDesktop) return void (window as any).__TAURI__.event.listen("reminder", (e: { payload: string }) => open(e.payload));
  navigator.serviceWorker?.addEventListener("message", (e) => e.data?.reminder && open(e.data.reminder));
  const id = new URLSearchParams(location.search).get("note");
  if (!id) return;
  history.replaceState(null, "", "/");
  open(id);
}

export async function copy(text: string) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    // navigator.clipboard doesn't exist on plain http:// addresses.
    const t = document.createElement("textarea");
    t.value = text;
    t.style.position = "fixed";
    t.style.opacity = "0";
    (document.querySelector("dialog[open]") ?? document.body).append(t);
    t.select();
    document.execCommand("copy");
    t.remove();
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
  // Safari only allows this when the promise is handed over during the click.
  await navigator.clipboard.write([new ClipboardItem({ "image/png": png() })]);
}

/** Files on the clipboard. Office apps add a picture of copied text; the text is what was meant. */
export function pastedFiles(data: DataTransfer): File[] {
  const files = [...data.files];
  return data.types.includes("text/plain") && data.types.some((t) => t === "text/html" || t === "text/rtf") ? [] : files;
}

/** WebKitGTK gives web pages neither dropped files nor pasted images, so on Linux the app shell reads them. */
export async function onNativeFiles(add: (files: File[]) => void, hover: (over: boolean) => void) {
  if (!isDesktop) return;
  const { listen } = (window as any).__TAURI__.event;
  const read = async (paths: string[]) => {
    const files = await Promise.all(
      paths.map(async (path) => {
        const bytes: ArrayBuffer = await invoke("read_file", { path }).catch(() => null);
        return bytes && new File([bytes], path.split(/[/\\]/).pop()!, { type: guessType(path) });
      }),
    );
    add(files.filter(Boolean));
  };
  await listen("tauri://drag-enter", () => hover(true));
  await listen("tauri://drag-leave", () => hover(false));
  await listen("tauri://drag-drop", (e: { payload: { paths: string[] } }) => (hover(false), read(e.payload.paths)));
}

export async function nativeClipboardImage(): Promise<File | null> {
  if (!isDesktop || !/Linux/.test(navigator.userAgent)) return null;
  const png: ArrayBuffer | null = await invoke("clipboard_image").catch(() => null);
  return png?.byteLength ? new File([png], "Pasted image.png", { type: "image/png" }) : null;
}

function guessType(path: string) {
  const types: Record<string, string> = {
    png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", gif: "image/gif", webp: "image/webp", svg: "image/svg+xml",
    avif: "image/avif", mp4: "video/mp4", webm: "video/webm", mov: "video/quicktime", mkv: "video/x-matroska",
    mp3: "audio/mpeg", ogg: "audio/ogg", wav: "audio/wav", m4a: "audio/mp4", flac: "audio/flac",
    pdf: "application/pdf", html: "text/html", htm: "text/html", txt: "text/plain", zip: "application/zip",
  };
  return types[path.split(".").pop()!.toLowerCase()] ?? "";
}

/** Text and files sent from the system's share menu, left for us by the service worker. */
export async function sharedContent() {
  if (!("caches" in window)) return null;
  const cache = await caches.open("share");
  const keys = await cache.keys();
  if (!keys.length) return null;
  let text = "";
  const files: File[] = [];
  for (const k of keys) {
    const res = (await cache.match(k))!;
    const name = res.headers.get("X-Name");
    if (name === null) text = await res.text();
    else files.push(new File([await res.blob()], decodeURIComponent(name), { type: res.headers.get("Content-Type") ?? "" }));
    await cache.delete(k);
  }
  return { text, files };
}

/* ---------- Updates of the desktop app ---------- */

/** Null when they are turned off with NOTEHEIM_UPDATES, so the switch can't change it. */
export const updates = (): Promise<boolean | null> => invoke("updates").catch(() => null);

export async function checkForUpdate() {
  const version: string | null = await invoke("check_update").catch(() => null);
  if (version && (await updates())) ui.update = version;
}

export async function setUpdates(on: boolean) {
  await invoke("set_updates", { on });
  ui.update = "";
  if (on) void checkForUpdate();
}

/** The app starts again as the new version. */
export async function installUpdate() {
  if (ui.updating) return;
  ui.updating = true;
  await invoke("install_update").catch(() => ui.say("The update couldn't be installed. Please try again later."));
  ui.updating = false;
}
