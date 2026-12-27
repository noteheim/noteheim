import { key } from "./account";
import { Notes, shareKey } from "./crypto";
import * as db from "./db";
import { formatPlace, moved, parsePlace, type Place } from "./geo";
import { locate } from "./platform";
import { openPosition } from "./share";
import { store } from "./store.svelte";
import { amend, send, setSignalHandler, signal } from "./sync";
import type { Message } from "./types";
import { ui } from "./ui.svelte";

/**
 * Live locations. The device that shares its location keeps the positions to itself and only sends them while somebody
 * looks: on another device of the account, or on the page of a public link. Whoever looks says so every 30 seconds.
 */
const LOOK = 30_000;
/** Two signals can get lost before the device stops sending. */
const LOOKED = 70_000;
const MOVING = 10_000;
const STILL = 30_000;
/** Servers drop what comes sooner. */
const SOONEST = 5000;

/** What this device shares. The other tabs of the browser see it too, and one of them goes on with it if this one closes. */
interface Here {
  id: string;
  place: Place;
  /** The last one that was sent to somebody. */
  sent?: Place;
}
const read = (): Here | null => JSON.parse(localStorage.getItem("live") ?? "null");
let here = $state.raw(read());
addEventListener("storage", (e) => {
  if (e.key !== "live") return;
  const before = here?.id;
  here = read();
  if (here && here.id !== before) void resumeLive();
});

function keep(h: Here | null) {
  here = h;
  if (h) localStorage.setItem("live", JSON.stringify(h));
  else localStorage.removeItem("live");
}

/** From other devices, by note. */
const newest = $state<Record<string, Place>>({});

export const isHere = (id: string) => here?.id === id;

/** Where a note says to be, with the newest position that this device knows. */
export function current(m: Message): Place | null {
  const note = parsePlace(m.body);
  if (!note?.live) return note;
  const known = [note, newest[m.id], here?.id === m.id ? here.place : undefined].filter((p) => p !== undefined);
  const place = known.reduce((a, b) => (b.at! > a.at! ? b : a));
  return { ...place, live: Math.min(...known.map((p) => p.live!)) };
}

/* ---------- Encryption ---------- */

const lock = (id: string) => new Notes(shareKey(key, id));
/** They all have the same length, otherwise it would tell something about the place. */
const sealPosition = (id: string, p: Place) => ({ data: lock(id).seal("live", formatPlace(p).padEnd(120)) });

/* ---------- Sharing ---------- */

let last: Place | null = null;
/** The position is still being followed, so the last one is where the device is now. */
let steady = false;
let lookedAt = 0;
let sentAt = 0;
let keptAt = 0;
/** Somebody has just started to look and has no position yet. */
let asked = false;
let finish = () => {};

export function startLive(p: Place, ms: number) {
  if (here) stopLive(here.id); // one at a time
  const now = Date.now();
  const place = { ...p, live: now + ms, at: now };
  const id = send(formatPlace(place))!;
  keep({ id, place });
  void resumeLive();
}

/** On this device or on another one, which notices it. */
export function stopLive(id: string, body = "") {
  const now = Date.now();
  const mine = here?.id === id ? here : null;
  // Positions that nobody has seen stay here.
  const place = mine ? (mine.sent ?? null) : (newest[id] ?? null);
  const note = parsePlace(store.visible.find((m) => m.id === id)?.body ?? body);
  const end = place ?? note;
  if (end) {
    amend(id, formatPlace({ ...end, live: now, at: end.at ?? now }));
    signal("live", id, sealPosition(id, { ...end, live: now, at: now }));
  }
  if (mine) (keep(null), finish());
}

/** Its time is over. The others know it by themselves, they only may not have the last place. */
function expire() {
  const { id, place, sent } = here!;
  if (sent) amend(id, formatPlace({ ...sent, live: place.live }));
  keep(null);
  finish();
}

/** Also after the app was closed and opened again. In a browser one tab does it, and the others wait for their turn. */
export async function resumeLive() {
  if (!here) return;
  const alone = navigator.locks ? (f: () => Promise<void>) => navigator.locks.request("live", f) : (f: () => Promise<void>) => f();
  await alone(async () => {
    if (!(here = read())) return;
    last = null;
    lookedAt = sentAt = keptAt = 0;
    const { id } = here;
    const over = new Promise<void>((done) => (finish = done));
    const stop = locate(
      (fix) => {
        last = { ...fix, at: Date.now() };
        steady = true;
        tick();
      },
      (text, denied) => {
        steady = false;
        if (!denied) return;
        ui.say(text, 8000);
        stopLive(id);
      },
    );
    const timer = setInterval(() => void check(id), SOONEST);
    await over;
    clearInterval(timer);
    stop();
  });
}

/** It may have been stopped or deleted on another device, or this one was signed out. */
async function check(id: string) {
  const m = store.visible.find((m) => m.id === id) ?? (await db.getMessage(id));
  if (read()?.id !== id) return ((here = read()), finish());
  if (!store.pending(id) && (!m || m.deleted || parsePlace(m.body)?.live !== here?.place.live)) return (keep(null), finish());
  tick();
}

function tick() {
  const now = Date.now();
  if (!here || !last) return;
  if (now >= here.place.live!) return expire();
  const place: Place = { ...last, live: here.place.live, at: steady ? now : last.at };
  const looked = now - lookedAt < LOOKED;
  if (looked && asked && now - sentAt < SOONEST) return void setTimeout(tick, SOONEST - (now - sentAt));
  if (!(looked && asked)) {
    // Timers are never exact.
    if (now - keptAt + 500 < (moved(here.place, place) ? MOVING : STILL)) return;
    if (place.at! <= here.place.at!) return; // nothing new since the signal was lost
  }
  keptAt = now;
  keep({ ...here, place, ...(looked && { sent: place }) });
  if (!looked) return;
  asked = false;
  sentAt = now;
  signal("live", here.id, sealPosition(here.id, place));
}

/* ---------- Looking ---------- */

setSignalHandler(({ watch, live }) => {
  if (watch && watch.id === here?.id) {
    lookedAt = Date.now();
    asked ||= watch.first;
    tick();
  }
  if (!live) return;
  const p = openPosition(lock(live.id), live.data, newest[live.id]);
  if (!p) return;
  if (live.id !== here?.id) newest[live.id] = p;
  else if (p.live! <= Date.now()) (keep(null), finish()); // stopped on another device, which also writes it down
});

/** Calls `say` every 30 seconds for as long as the element is on the screen. */
export function whileSeen(el: Element, say: () => void) {
  let seen = false;
  let timer = 0;
  const update = () => {
    const on = seen && !document.hidden;
    if (on === !!timer) return;
    clearInterval(timer);
    timer = on ? window.setInterval(say, LOOK) : 0;
    if (on) say();
  };
  const screen = new IntersectionObserver((e) => ((seen = e.at(-1)!.isIntersecting), update()));
  screen.observe(el);
  document.addEventListener("visibilitychange", update);
  return () => (clearInterval(timer), screen.disconnect(), document.removeEventListener("visibilitychange", update));
}

/** Somebody looks at the location of another device. */
export const look = (id: string) => signal("watch", id, { first: !((newest[id]?.at ?? 0) > Date.now() - STILL - SOONEST) });
