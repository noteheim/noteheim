import { notes, setKey } from "./account";
import { api, ApiError, refusal, server, uuid } from "./api";
import * as db from "./db";
import { warn } from "./limits";
import { aborts, pump, retryBig, takeDraft } from "./outbox";
import { fetchPreview } from "./platform";
import type { View } from "./polls.svelte";
import * as reminders from "./reminders";
import { store } from "./store.svelte";
import { onlyLink } from "./text";
import type { Me, Message, WireMessage } from "./types";
import { ui } from "./ui.svelte";

/** The server answers a ping. Longer silence means that the connection is dead. */
const PING = 60_000;
const SILENCE = 90_000;
/** An answer to a ping that takes longer probably won't come. If it does, there was one connection too many. */
const ANSWER = 1500;

/** What this device knows of the account's changes. */
export let cursor = 0;
export let running = false;
/** Says to the server which changes are from here, so that it doesn't send them back. */
export const tab = uuid().replaceAll("-", "");
let stream: AbortController | undefined;
let lastByte = 0;
let socket: WebSocket | undefined;
const waiting = new Set<() => void>();

/** Sleeps, but wakes early when the network or the app comes back. */
export const pause = (ms: number) =>
  new Promise<void>((resolve) => {
    const done = () => {
      clearTimeout(timer);
      waiting.delete(done);
      resolve();
    };
    const timer = setTimeout(done, ms);
    waiting.add(done);
  });
const wake = () => [...waiting].forEach((w) => w());
/** The cloud says when it goes on after too much of something. */
export const until = (e: unknown) => (e instanceof ApiError && e.status === 429 && e.extra.until ? Math.min(Math.max(1000, e.extra.until - Date.now()), 2 ** 31 - 1) : null);
export const backoff = (attempt: number) => Math.min(30_000, 500 * 2 ** attempt) * (0.75 + Math.random() / 2);

/* ---------- Receiving ---------- */

export async function start(me: Me) {
  store.me = me;
  running = true;
  // Without this, a browser that needs space may delete the key and the notes, and ask for the password again.
  // Firefox would show a question, and it hardly ever deletes anything.
  if (!/Firefox/.test(navigator.userAgent)) void navigator.storage?.persist?.().catch(() => {});
  cursor = (await db.getMeta<number>("cursor")) ?? 0;
  await takeDraft();
  pump("text");
  pump("upload");
  void reminders.load();
  if (store.local) {
    store.complete = true;
    return void addOldPreviews();
  }
  void follow();
}

/** Called after every change from the server, and with the id of a note that this device has just changed. */
export let listed = async (_own?: string) => {};
export const setListHandler = (f: typeof listed) => (listed = f);

type PollChange = View & { id: string };
/** Polls that have changed, with the votes that are new. Whoever shows one loads the rest itself. */
let polled = (_: PollChange[]) => {};
export const setPollHandler = (f: typeof polled) => (polled = f);

/** About a live location, passed on by the server from other devices and from visitors of a public link. It keeps nothing of it. */
interface Signals {
  watch?: { id: string; first: boolean };
  live?: { id: string; data: string };
}
/** What the server sends. The first one of a connection has notes, `me`, `push` and `lists`. */
interface Update extends Signals {
  messages?: WireMessage[];
  cursor?: number;
  /** The server's database is older than ours, because it was restored from a backup. */
  reset?: boolean;
  /** It waits until it's asked for the rest. */
  more?: boolean;
  me?: Me;
  /** Some browser of the account wants to be woken up for reminders. */
  push?: boolean;
  /** The notes with a copy behind a public link: at first all of them, then only what has changed. Version 0 means that the copy is gone. */
  lists?: typeof store.lists;
  polls?: PollChange[];
  /** Only from the cloud, like the next one: something will soon be too much. */
  limit?: { kind: Parameters<typeof warn>[0]; left: number; until: number };
  /** Files that were deleted to make space. */
  removed?: string[];
}
let heard = (_: Signals) => {};
export const setSignalHandler = (f: typeof heard) => (heard = f);
/** If it gets lost, the next one follows soon. */
export function signal(what: keyof Signals, id: string, content: object) {
  if (socket?.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ [what]: { id, ...content } }));
}

async function follow() {
  for (let attempt = 0; running; attempt++) {
    let rest: number | null = null;
    try {
      if (!cursor) await firstLoad();
      void backfill().then(() => (addOldPreviews(), reminders.renew()));
      stream = new AbortController();
      lastByte = Date.now();
      await connect(stream.signal, () => {
        attempt = 0;
        store.connection++;
        if (store.online) return;
        store.online = true;
        wake(); // the outbox may be waiting for the server to come back
        void reminders.renew();
      });
    } catch (e) {
      if (signedOut(e)) return;
      rest = until(e);
      if (e instanceof ApiError && e.status === 403 && !attempt) ui.say(e.message, 12_000); // suspended
    }
    if (!running) return;
    // Reconnecting on purpose (app resumed) is immediate and doesn't flash "Connecting".
    if (stream?.signal.reason === "resume") {
      attempt = -1;
      continue;
    }
    store.online = false;
    await pause(rest ?? backoff(attempt));
  }
}

const ping = () => socket?.readyState === WebSocket.OPEN && (socket.send("ping"), true);

/** Ends or throws when the connection does. `ready` is called after the first message. */
async function connect(signal: AbortSignal, ready: () => void) {
  const url = `${(server.url || location.origin).replace(/^http/, "ws")}/api/events?since=${cursor}&as=${tab}`;
  // It can't send headers. The desktop app has no cookie, so its token goes where the protocols are.
  const ws = (socket = new WebSocket(url, server.token ? ["noteheim", server.token] : []));
  const timer = setInterval(ping, PING);
  let opened = false;
  let first = true;
  try {
    await new Promise<void>((resolve, reject) => {
      signal.addEventListener("abort", () => resolve());
      ws.onopen = () => (opened = true);
      ws.onmessage = ({ data }) => {
        lastByte = Date.now();
        if (signal.aborted || data === "pong") return;
        try {
          const update: Update = JSON.parse(data);
          got(update);
          if (first) ready();
          first = false;
          if (update.more) ws.send("more");
        } catch (e) {
          reject(e);
        }
      };
      ws.onclose = ({ code, reason }) => {
        // Too many tabs. Coming back at once would close the next one. When somebody looks at this one, it doesn't wait.
        if (code === 1008) return reject(new ApiError(429, reason, { until: Date.now() + 60_000 }));
        if (code < 4400) return resolve();
        reject(refusal(code - 4000, reason.startsWith("{") ? reason : JSON.stringify({ error: reason })));
      };
    });
  } finally {
    clearInterval(timer);
    ws.close();
  }
  // Browsers don't say why a connection was refused, for example by Cloudflare before it reached the server.
  if (!opened && !signal.aborted) await api("GET", "/api/me");
}

function got(u: Update) {
  if (u.push !== undefined) localStorage.setItem("wakes", u.push ? "1" : "");
  // Only the first message of a connection has both.
  if (u.lists) store.lists = u.me ? u.lists : [...store.lists.filter((l) => !u.lists!.some((n) => n.id === l.id)), ...u.lists.filter((l) => l.version)];
  if (u.messages) receive(u.messages, u.cursor!, u.reset);
  if (u.messages || u.lists) void listed();
  if (u.watch || u.live) heard(u);
  if (u.polls) polled(u.polls);
  if (u.limit) warn(u.limit.kind, u.limit.left, u.limit.until);
  if (u.removed) store.markRemoved(u.removed);
  const plan = store.me!.plan;
  if (u.me) {
    store.me = u.me;
    store.snapshot();
  }
  if (u.removed || plan !== store.me!.plan) retryBig();
}

/** The time of a reminder for the server, if somebody needs it there. The first message of a connection says so. */
export async function pushAt(at: number | null | undefined) {
  if (!at) return undefined;
  if (!store.online) await pause(5000);
  return localStorage.getItem("wakes") ? at : undefined;
}

export const UNREADABLE = "This note can't be decrypted.";
export function open({ data, ...m }: WireMessage): Message {
  let message: Message = { ...m, body: "", files: [] };
  try {
    if (data) message = { ...m, ...notes!.open(m.id, data) };
  } catch {
    message.body = UNREADABLE;
  }
  reminders.track(message);
  return message;
}

function receive(wire: WireMessage[], at: number, reset?: boolean) {
  if (reset) {
    // Unsent changes are kept.
    cursor = 0;
    store.reset();
    void db.clear(["messages", "meta"]);
    return;
  }
  cursor = at;
  if (!wire.length) return; // only what this device has sent itself
  const messages = wire.map(open);
  store.merge(messages);
  // Messages and cursor are stored together: the cursor never points past something we don't have.
  void db.saveMessages(messages, { cursor });
  addPreviews(messages);
}

/** After this long, a page that can't be reached is left as a plain link. */
const GIVE_UP = 7 * 24 * 3600_000;
const tried = new Set<string>();
let previews = Promise.resolve();

/**
 * The sender only marks a single link. The first device that can open pages adds the title, for all the others too.
 * An unreachable page is tried again when the app is opened the next time.
 */
export function addPreviews(messages: Message[]) {
  for (const m of messages) {
    const url = onlyLink(m.body);
    const version = `${m.id} ${m.seq}`;
    if (!fetchPreview || !url || !m.preview || m.preview.title || tried.has(version)) continue;
    tried.add(version);
    previews = previews.then(() => addPreview(m, url)).catch(() => {});
  }
}

async function addPreview(m: Message, url: string) {
  const mine = notes;
  const preview = await fetchPreview!(url).catch((e) => {
    if (Date.now() - (m.edited_at ?? m.created_at) < GIVE_UP) throw e;
    return null;
  });
  await improve({ ...m, preview }, mine);
}

export const future = (at?: number | null) => (at && at > Date.now() ? at : null);

async function improve(m: Message, mine: typeof notes) {
  if (!mine) {
    const next = { ...m, seq: m.seq! + 1 };
    if (await db.replaceMessage(next)) store.merge([next]);
    return;
  }
  // The server ignores it if the note has changed in the meantime. The result arrives through the stream.
  const data = mine.seal(m.id, { body: m.body, files: m.files, preview: m.preview, remind_at: m.remind_at, pinned_at: m.pinned_at, archived_at: m.archived_at });
  await api("PATCH", `/api/messages/${m.id}`, { data, seq: m.seq, push_at: await pushAt(future(m.remind_at)) });
}

/** Links that arrived with the history, or whose page couldn't be reached the last time. */
let checkedOld = false;
async function addOldPreviews() {
  if (!fetchPreview || checkedOld || !store.complete) return;
  checkedOld = true;
  addPreviews(await db.withoutTitle());
}

/** Where backfill() continues if the browser refuses storage. */
let oldest: number | undefined;

/** A new device shows the latest messages at once. Everything older follows in backfill(). */
async function firstLoad() {
  const page = await api<{ messages: WireMessage[]; cursor: number; more: boolean }>("GET", "/api/messages");
  const messages = page.messages.map(open);
  store.merge(messages);
  store.atStart = store.complete = !page.more;
  oldest = page.messages.at(-1)?.created_at;
  await db.saveMessages(messages, { cursor: page.cursor, complete: !page.more, oldest });
  cursor = page.cursor;
}

let backfilling = false;
async function backfill() {
  if (backfilling || store.complete) return;
  backfilling = true;
  try {
    let before = (await db.getMeta<number>("oldest")) ?? oldest;
    while (running && before && !store.complete) {
      const page: { messages: WireMessage[]; more: boolean } = await api("GET", `/api/messages?before=${before}`);
      oldest = before = page.messages.at(-1)?.created_at ?? before;
      const messages = page.messages.map(open);
      if (!(await db.saveMessages(messages, { oldest: before, complete: !page.more }))) (store.volatile = true), store.merge(messages, true);
      store.track(messages);
      store.atStart = false; // more to scroll to
      store.complete = !page.more;
    }
  } catch (e) {
    signedOut(e); // otherwise the next connection continues from `oldest`
  } finally {
    backfilling = false;
  }
}

/** Drops the current connection without trusting it, and catches up on a new one. */
export function resume() {
  if (!running) return;
  stream?.abort("resume");
  wake();
}

/** A new connection costs more than the answer to a ping, so only a dead one is replaced. */
let checking = false;
async function check(dead: () => void) {
  if (checking) return;
  const asked = Date.now();
  if (!ping()) return dead();
  checking = true;
  await new Promise((r) => setTimeout(r, ANSWER));
  checking = false;
  if (lastByte < asked) dead();
}

let hiddenAt = 0;
document.addEventListener("visibilitychange", () => {
  if (document.hidden) {
    hiddenAt = Date.now();
    store.writeSnapshot();
  } else if (Date.now() - hiddenAt > 1000) void check(resume);
});
addEventListener("pageshow", (e) => e.persisted && resume());
addEventListener("online", resume);
setInterval(() => {
  if (!running || Date.now() - lastByte <= SILENCE) return;
  // Not resume(), which would also cut short a wait for the next day.
  // A computer that slept was silent too, but its connection may still work.
  void check(() => stream?.abort("silence"));
}, 5000);

/** Called when the server no longer knows this device. */
let onSignedOut = () => {};
export const setSignedOutHandler = (f: () => void) => (onSignedOut = f);
export function signedOut(e: unknown) {
  if (!(e instanceof ApiError && e.status === 401)) return false;
  running = false;
  store.online = false;
  onSignedOut();
  return true;
}

/** Until start() is called again. */
export function halt() {
  running = checkedOld = store.online = false;
  tried.clear();
  wake();
}

export async function stop() {
  halt();
  stream?.abort("stop");
  for (const a of aborts.values()) a.abort();
  store.me = null;
  setKey("");
  reminders.forget();
  localStorage.removeItem("live");
  localStorage.removeItem("edit");
  localStorage.removeItem("snippet");
  localStorage.removeItem("transcribe");
  localStorage.removeItem("wakes");
  store.outbox = [];
  store.reset();
  await db.clear();
  if ("caches" in window) for (const k of await caches.keys()) if (k.startsWith("media")) await caches.delete(k);
}
