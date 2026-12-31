import { isDesktop } from "./api";
import { mapsLink, type Place } from "./geo";
import type { Preview } from "./types";
import { ui } from "./ui.svelte";

/** The few things a browser tab and the desktop app do differently. */
export const invoke = (command: string, args?: object, options?: object): Promise<any> => (window as any).__TAURI__.core.invoke(command, args, options);

/** Whose look the desktop app takes on, see shell.css. */
export const shell = !isDesktop ? "" : /Mac/.test(navigator.userAgent) ? "macos" : /Linux/.test(navigator.userAgent) ? "linux" : "windows";
/** There the header bar isn't in the page, see desktop/src/linux.rs. */
export const gtk = shell === "linux";

export const isTouch = matchMedia("(pointer: coarse)").matches;

/** The desktop app can write WebP where its webview can't, on a Mac. Null in a browser. */
export async function nativeWebp(c: HTMLCanvasElement, quality: number): Promise<Blob | null> {
  if (!isDesktop) return null;
  const { data } = c.getContext("2d")!.getImageData(0, 0, c.width, c.height);
  const headers = { width: String(c.width), height: String(c.height), quality: String(quality * 100) };
  const webp: ArrayBuffer | null = await invoke("encode_webp", data.buffer, { headers }).catch(() => null);
  return webp?.byteLength ? new Blob([webp], { type: "image/webp" }) : null;
}

/* ---------- Videos and sounds in the Linux app, see desktop/src/linux/media.rs ---------- */

const PIECE = 8 * 1024 * 1024;
/** Hands a file over to the app and returns its id there. */
export async function hold(file: Blob, id: string) {
  for (let offset = 0; offset < file.size || !offset; offset += PIECE)
    await invoke("hold", await file.slice(offset, offset + PIECE).arrayBuffer(), { headers: { id, offset: String(offset) } });
}
export const release = (id: string) => void invoke("release", { id }).catch(() => {});

let media: Promise<string> | undefined;
/** Where a player finds a file. The url of one that was handed over is "held:" and its id. */
export async function mediaUrl(source: { url: string; key: string; size: number; mime: string; name: string }) {
  const start = await (media ??= invoke("media"));
  if (!start) throw new Error("There is no server");
  return start + encodeURIComponent(JSON.stringify(source));
}

/** What a click on a link to it would do. */
export function download(name: string, file: Blob) {
  const a = document.createElement("a");
  a.href = URL.createObjectURL(file);
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 60_000);
}

/** Saves a text that isn't a file yet. */
export async function saveText(name: string, text: string) {
  if (isDesktop) return invoke("local_file", new TextEncoder().encode(text), { headers: { name: encodeURIComponent(name), open: "false" } }).catch(() => ui.say(`${name} couldn't be saved`));
  download(name, new Blob([text], { type: "text/markdown;charset=utf-8" }));
}

/** In one tab at a time, the others wait for their turn. Without HTTPS browsers can't do that. */
export const alone = async (name: string, f: () => Promise<void>): Promise<void> => (navigator.locks ? navigator.locks.request(name, f) : f());

/* ---------- Location ---------- */

const LOST = `Your location can't be found. It may help to ${gtk ? "turn on Wi-Fi and Location in the privacy settings of this computer" : "go outside or to turn on Wi-Fi"}.`;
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
  ui.ring(`Reminder: ${text}`);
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
  if (gtk) return invoke("copy", { text });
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

/** Files on the clipboard. Office apps add a picture of copied text; the text is what was meant. */
export function pastedFiles(data: DataTransfer): File[] {
  const files = [...data.files];
  return data.types.includes("text/plain") && data.types.some((t) => t === "text/html" || t === "text/rtf") ? [] : files;
}

/** WebKitGTK gives web pages neither dropped files nor pasted images, so on Linux the app shell reads them. */
export async function onNativeFiles(add: (files: File[]) => void, hover: (over: boolean) => void, insert: (text: string) => void) {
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
  await listen("insert", (e: { payload: string }) => insert(e.payload));
}

/** What the header bar of GTK shows, and what is chosen in it. */
export const setHeader = (header: { chat?: boolean; status?: string; update?: string; updating?: boolean }) => void (gtk && invoke("header", header));
export const onHeader = (choose: (what: "search" | "settings" | "install") => void) =>
  void (gtk && (window as any).__TAURI__.event.listen("header", (e: any) => choose(e.payload)));
if (gtk) {
  void (window as any).__TAURI__.event.listen("say", (e: { payload: string }) => ui.say(e.payload));
  let covered = 0;
  new MutationObserver(() => {
    const by = document.querySelectorAll("dialog[open]").length;
    if (by !== covered) void invoke("covered", { by: (covered = by) });
  }).observe(document, { subtree: true, childList: true, attributeFilter: ["open"] });
}

function guessType(path: string) {
  const types: Record<string, string> = {
    png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", gif: "image/gif", webp: "image/webp", svg: "image/svg+xml",
    avif: "image/avif", mp4: "video/mp4", m4v: "video/mp4", wmv: "video/x-ms-wmv", avi: "video/x-msvideo", mpg: "video/mpeg", "3gp": "video/3gpp", webm: "video/webm", mov: "video/quicktime", mkv: "video/x-matroska",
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

/** If the app checks by itself. Null when it's turned off with NOTEHEIM_UPDATES, so nothing here can change it. */
export const updates = (): Promise<boolean | null> => invoke("updates").catch(() => null);

/** `install` is false in a Flatpak, which the app can't update by itself. */
type Newer = { version: string; install: boolean };

export async function checkForUpdate() {
  const found: Newer | null = await invoke("check_update", { byHand: false }).catch(() => null);
  if (found?.install && (await updates())) ui.update = found.version;
}

/** Null when this is the newest version. Throws when nobody could tell. */
export async function checkNow(): Promise<Newer | null> {
  const late = new Promise<never>((_, failed) => setTimeout(failed, 20_000));
  // An answer that comes at once looks as if nothing has happened.
  const shown = new Promise((done) => setTimeout(done, 600));
  const found = await Promise.race([invoke("check_update", { byHand: true }) as Promise<Newer | null>, late]).finally(() => shown);
  ui.update = found?.install ? found.version : "";
  return found;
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
