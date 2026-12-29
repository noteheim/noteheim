import { key } from "./account";
import { api, isDesktop } from "./api";
import * as db from "./db";
import { summary } from "./geo";
import { notify } from "./platform";
import { store } from "./store.svelte";
import type { Message } from "./types";
import { ui } from "./ui.svelte";

/**
 * The time of a reminder is a part of the encrypted note, so every device rings by itself while the app is running.
 * A browser can also be woken up by the server (Web Push). Only once somebody turns that on, the server gets the times.
 */
const WEEK = 7 * 24 * 3600_000;

/** Notes with a reminder, also those that aren't in the window. Until the local ones are read, everything that arrives. */
const tracked = new Map<string, Message>();
let loaded = false;
let renewed = false;

export function track(m: Message) {
  // What the server says can be older than a reminder that is still in the outbox.
  if (!loaded || (!m.deleted && (m.remind_at || store.reminding(m.id)))) tracked.set(m.id, m);
  else tracked.delete(m.id);
}

/** Its reminder was changed here, and that is still in the outbox. ring() puts it on top. */
export const follow = (m: Message) => void tracked.set(m.id, m);

/** This browser can be woken up. Not on plain http://, and on an iPhone only from the Home Screen. */
export const canPush = import.meta.env.PROD && !isDesktop && "serviceWorker" in navigator && "PushManager" in window && "Notification" in window;
const subscription = async () => (await navigator.serviceWorker.getRegistration())?.pushManager.getSubscription();

export async function load() {
  loaded = false;
  tracked.clear();
  const kept = await db.withReminder();
  // One that was just set isn't in the note yet.
  for (const o of store.outbox) if (o.kind === "remind") kept.push(...[await db.getMessage(o.id)].filter((m) => !!m));
  const known = new Map([...kept, ...store.messages].map((m) => [m.id, m]));
  for (const m of store.overlay([...known.values()])) if (m.remind_at && !m.deleted && !tracked.has(m.id)) tracked.set(m.id, m);
  store.push = canPush && Notification.permission === "granted" && !!(await subscription());
  loaded = true;
  for (const m of tracked.values()) track(m);
  // Shows what was missed right away. With push it waits for the next round, which knows whether the server is there.
  // The first time, ring() also notes since when the device is signed in, and what is due before that doesn't ring.
  if (!store.push || !localStorage.getItem("rung")) ring();
  void renew();
}

export function forget() {
  loaded = renewed = store.push = false;
  tracked.clear();
  localStorage.removeItem("rung");
  localStorage.removeItem("pushed");
}

/** Rings what is due, also what was missed in the last week while the app was closed. Never what is older than this sign-in. */
function ring() {
  if (!loaded || !store.me) return;
  const now = Date.now();
  const before = localStorage.getItem("rung");
  const rung: { since: number; done: Record<string, number> } = before ? JSON.parse(before) : { since: now, done: {} };
  const oldest = Math.max(rung.since, now - WEEK);
  for (const [id, at] of Object.entries(rung.done)) if (at < oldest) delete rung.done[id];
  const due = store.overlay([...tracked.values()]).filter((m) => m.remind_at && m.remind_at > oldest && m.remind_at <= now && rung.done[m.id] !== m.remind_at);
  for (const m of due) rung.done[m.id] = m.remind_at!;
  const after = JSON.stringify(rung);
  if (after !== before) localStorage.setItem("rung", after);
  // Otherwise the service worker does it. Both say it in the same notification.
  if (!store.push || !store.online) for (const m of due) void notify(m.id, summary(m));
}
setInterval(ring, 5000);

/* ---------- Waking up a closed browser ---------- */

async function register() {
  const { key: signer } = await api<{ key: string }>("GET", "/api/push");
  const { pushManager } = await navigator.serviceWorker.ready;
  let sub = await pushManager.getSubscription();
  const theirs = sub?.options.applicationServerKey;
  if (theirs && btoa(String.fromCharCode(...new Uint8Array(theirs))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=/g, "") !== signer) {
    await sub!.unsubscribe(); // made for another server, or for its lost database
    sub = null;
  }
  sub ??= await pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: signer });
  const { endpoint, keys } = sub.toJSON();
  await db.setMeta("key", key); // the service worker can't read localStorage
  const reminders = [...tracked.values()].filter((m) => m.seq && m.remind_at && m.remind_at > Date.now()).map((m) => ({ id: m.id, seq: m.seq, at: m.remind_at }));
  await api("PUT", "/api/push", { endpoint, ...keys, reminders });
  localStorage.setItem("pushed", today(endpoint));
}
const today = (endpoint?: string) => `${new Date().toDateString()} ${endpoint}`;

/**
 * Once after every start, when all of the history is here. The browser may have changed the address, or this is a new
 * sign-in. The same address is sent once a day.
 */
export async function renew() {
  if (renewed || !loaded || !store.push || !store.complete || !store.online) return;
  renewed = true;
  // The server says that nobody wants to be woken up when it has lost its database.
  if (localStorage.getItem("wakes") && localStorage.getItem("pushed") === today((await subscription())?.endpoint)) return;
  await register().catch(() => (renewed = false));
}

export async function setPush(on: boolean) {
  if (!on) {
    await api("DELETE", "/api/push");
    store.push = false;
    localStorage.removeItem("pushed");
    await (await subscription())?.unsubscribe();
    await db.setMeta("key", "");
    return;
  }
  const text = "To wake up this device, the server has to know when your reminders are due, so their times will no longer be encrypted. What the notes say stays encrypted.";
  if (!(await ui.ask(text, "Turn on", false))) return;
  if ((await Notification.requestPermission()) !== "granted") return ui.say("Notifications are blocked. Allow them for this site in the browser's settings.");
  await register();
  store.push = true;
}
