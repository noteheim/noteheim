// Opens the app without the network, keeps recent pictures, and receives files from the system share menu.
// It's built by itself into /sw.js, see vite.config.ts, which also says the version and the files of the app.
import { FRAME, Notes, openFrames, SEALED_FRAME } from "./lib/crypto";
import { summary } from "./lib/geo";

const SHELL = `shell-${__VERSION__}`;
const MEDIA = "media-2";
const MEDIA_LIMIT = 600;

addEventListener("install", (e) => e.waitUntil(caches.open(SHELL).then((c) => c.addAll(__FILES__))));
addEventListener("activate", (e) =>
  e.waitUntil(
    caches
      .keys()
      .then((keys) => Promise.all(keys.filter((k) => k.startsWith("shell-") && k !== SHELL).map((k) => caches.delete(k))))
      .then(() => clients.claim()),
  ),
);
addEventListener("message", (e) => e.data === "activate" && skipWaiting());

addEventListener("fetch", (e) => {
  const { request } = e;
  const url = new URL(request.url);
  const at = (prefix) => url.pathname.startsWith(prefix);
  // A public link needs the server anyway, and its page has to be as new as what the server says about it.
  if (url.origin !== location.origin || at("/api/") || at("/s/")) return;
  if (request.method === "POST" && url.pathname === "/share") return e.respondWith(receiveShare(request));
  if (request.method !== "GET") return;
  // Players and new tabs can't decrypt by themselves. The app can, and asks with fetch().
  if (at("/files/") && request.destination) return e.respondWith(decrypted(request, url.pathname.slice(7)));
  if (at("/thumbs/") || at("/files/")) return e.respondWith(media(e));
  e.respondWith(shell(request.mode === "navigate" ? "/" : url.pathname, request));
});

async function shell(path, request) {
  return (await (await caches.open(SHELL)).match(path)) ?? fetch(request);
}

async function media(e) {
  const cache = await caches.open(MEDIA);
  const hit = await cache.match(e.request);
  if (hit) return hit;
  const res = await fetch(e.request);
  if (res.status === 200 && Number(res.headers.get("content-length")) < 20e6) {
    const copy = res.clone();
    e.waitUntil(store(cache, e.request, copy).catch(() => {})); // storage full: just not cached
  }
  return res;
}

async function store(cache, request, response) {
  await cache.put(request, response);
  const keys = await cache.keys(); // oldest first
  await Promise.all(keys.slice(0, Math.max(0, keys.length - MEDIA_LIMIT)).map((k) => cache.delete(k)));
}

/* ---------- Reminders ---------- */

addEventListener("push", (e) => e.waitUntil(remind(e.data.json())));
addEventListener("notificationclick", (e) => {
  e.notification.close();
  e.waitUntil(openNote(e.notification.tag));
});

/** The push has the encrypted note in it, unless it's too long. The app stores the key while this is turned on. */
async function remind({ id, data }) {
  const key = await stored("meta", "key");
  let note;
  try {
    note = new Notes(key).open(id, data);
  } catch {
    note = await stored("messages", id);
  }
  // Browsers take the permission away when a push shows nothing.
  await registration.showNotification("Reminder", { body: (note && summary(note)) || "Open Noteheim to see the note", tag: id, icon: "/icon-192.png" });
}

async function openNote(id) {
  const [window] = await clients.matchAll({ type: "window" });
  if (!window) return clients.openWindow(`/?note=${id}`);
  window.postMessage({ reminder: id });
  return window.focus();
}

/* ---------- Files ---------- */

/** Something the app has stored. */
function stored(store, key) {
  return new Promise((resolve) => {
    const req = indexedDB.open("noteheim");
    req.onerror = () => resolve();
    req.onupgradeneeded = () => req.transaction.abort(); // there is no database, don't create an empty one
    req.onsuccess = () => {
      const get = req.result.transaction(store).objectStore(store).get(key);
      get.onsuccess = get.onerror = () => (req.result.close(), resolve(get.result));
    };
  });
}

/** Downloads from the frame where the wanted part starts, and decrypts one frame after another. */
async function decrypted(request, id) {
  // The key, size, type and name, stored right before the app uses the address.
  const f = await stored("meta", `file:${id}`);
  if (!f) return fetch(request);
  const wanted = /^bytes=(\d*)-(\d*)$/.exec(request.headers.get("range") ?? "");
  let from = 0;
  let to = f.size - 1;
  if (wanted?.[1]) [from, to] = [Number(wanted[1]), Math.min(to, wanted[2] ? Number(wanted[2]) : to)];
  else if (wanted?.[2]) from = Math.max(0, f.size - Number(wanted[2]));
  if (wanted && from > to) return new Response(null, { status: 416, headers: { "Content-Range": `bytes */${f.size}` } });

  let frame = Math.floor(from / FRAME);
  const last = Math.floor(Math.max(0, to) / FRAME);
  const abort = new AbortController();
  const res = await fetch(`/files/${id}`, {
    headers: wanted ? { Range: `bytes=${frame * SEALED_FRAME}-${(last + 1) * SEALED_FRAME - 1}` } : {},
    signal: abort.signal,
  });
  if (res.status !== (wanted ? 206 : 200)) return res.ok ? Response.error() : res;
  const frames = openFrames(f.key, res.body, frame);
  const body = new ReadableStream({
    async pull(controller) {
      const { value: plain, done } = await frames.next();
      if (done) return frame > last || !f.size ? controller.close() : controller.error(new Error("The file is not complete"));
      const start = frame * FRAME;
      controller.enqueue(plain.subarray(Math.max(0, from - start), Math.min(plain.length, to + 1 - start)));
      if (++frame > last) controller.close();
    },
    cancel: () => abort.abort(),
  });
  const headers = {
    "Content-Type": f.mime,
    "Content-Length": `${to - from + 1}`,
    "Accept-Ranges": "bytes",
    "X-Content-Type-Options": "nosniff",
    "Content-Disposition": `inline; filename*=UTF-8''${encodeURIComponent(f.name)}`,
  };
  if (wanted) headers["Content-Range"] = `bytes ${from}-${to}/${f.size}`;
  // Uploaded HTML and SVG may run scripts, but in an isolated origin that can't reach the notes.
  // PDFs are exempt because browsers refuse to open their viewer in a sandbox.
  if (f.mime !== "application/pdf") headers["Content-Security-Policy"] = "sandbox allow-scripts allow-popups";
  return new Response(body, { status: wanted ? 206 : 200, headers });
}

async function receiveShare(request) {
  const form = await request.formData();
  const cache = await caches.open("share");
  const text = ["title", "text", "url"].map((k) => form.get(k)).filter(Boolean).join("\n");
  if (text) await cache.put("/share/text", new Response(text));
  for (const [i, f] of form.getAll("files").entries()) {
    const headers = { "Content-Type": f.type, "X-Name": encodeURIComponent(f.name) };
    await cache.put(`/share/${i}`, new Response(f, { headers }));
  }
  return Response.redirect("/", 303);
}
