import { key, notes, setKey } from "./account";
import { api, ApiError, headers, refusal, server, toError, uuid } from "./api";
import { shareKey } from "./crypto";
import * as db from "./db";
import { lock } from "./guest.svelte";
import { loadFile, type Prepared } from "./media";
import { warn } from "./limits";
import { fetchPreview } from "./platform";
import * as reminders from "./reminders";
import { parsePlace, written } from "./geo";
import type { View } from "./polls.svelte";
import { fitsLink, isSnippet } from "./snippet";
import { store } from "./store.svelte";
import { onlyLink } from "./text";
import type { FileInfo, Me, Message, Op, WireMessage } from "./types";
import { sendFile } from "./upload";
import { ui } from "./ui.svelte";
import { measure } from "./wave";

/** The server sends a heartbeat every 15 s, the cloud answers one of ours every minute. Longer silence means the connection is dead. */
const SILENCE = 25_000;
const CLOUD_SILENCE = 90_000;
const PING = 60_000;
/** An answer to a ping that takes longer probably won't come. If it does, there was one connection too many. */
const ANSWER = 1500;
/** Bigger files are uploaded from the original instead of being copied into browser storage first. */
const COPY_LIMIT = 200 * 1024 * 1024;

let cursor = 0;
let running = false;
let stream: AbortController | undefined;
let lastByte = 0;
/** Asks the cloud for a sign of life. False when there is no open connection. */
let ping = () => false;
const waiting = new Set<() => void>();
const uploads = new Map<string, db.Upload>();
const aborts = new Map<string, AbortController>();

/** Sleeps, but wakes early when the network or the app comes back. */
const pause = (ms: number) =>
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
const until = (e: unknown) => (e instanceof ApiError && e.status === 429 && e.extra.until ? Math.min(Math.max(1000, e.extra.until - Date.now()), 2 ** 31 - 1) : null);
const backoff = (attempt: number) => Math.min(30_000, 500 * 2 ** attempt) * (0.75 + Math.random() / 2);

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
let listed = async (_own?: string) => {};
export const setListHandler = (f: typeof listed) => (listed = f);

/** Polls that have changed, with the votes that are new. Whoever shows one loads the rest itself. */
let polled = (_: (View & { id: string })[]) => {};
export const setPollHandler = (f: typeof polled) => (polled = f);

interface Batch extends Signals {
  messages: WireMessage[];
  cursor: number;
  reset: boolean;
  /** Only from the cloud, which waits until it's asked for the rest. */
  more?: boolean;
  /** All checklists and snippets with a public link, when something about them has changed. */
  lists?: typeof store.lists;
  polls?: (View & { id: string })[];
}

/** About a live location, passed on by the server from other devices and from visitors of a public link. It keeps nothing of it. */
interface Signals {
  watch?: { id: string; first: boolean };
  live?: { id: string; data: string };
}
let heard = (_: Signals) => {};
export const setSignalHandler = (f: typeof heard) => (heard = f);
let socket: WebSocket | undefined;
/** If it gets lost, the next one follows soon. */
export function signal(what: keyof Signals, id: string, content: object) {
  if (store.local) return;
  if (!server.cloud) return void api("POST", `/api/messages/${id}/${what}`, content).catch(() => {});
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
      let first = true;
      await (server.cloud ? overSocket : overStream)(stream.signal, (batch) => {
        // A new connection doesn't say that there are none.
        if (batch.lists || !store.online) store.lists = batch.lists ?? [];
        receive(batch);
        heard(batch);
        void listed();
        if (batch.polls) polled(batch.polls);
        if (first) store.connection++;
        first = false;
        attempt = 0;
        if (!store.online) {
          store.online = true;
          wake(); // the outbox may be waiting for the server to come back
          void reminders.renew();
        }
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

/** Both end or throw when the connection does. */
async function overStream(signal: AbortSignal, got: (batch: Batch) => void) {
  const res = await fetch(`${server.url}/api/events?since=${cursor}`, { headers: headers(), signal, cache: "no-store" });
  if (!res.ok) throw await toError(res);
  const reader = res.body!.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = "";
  for (;;) {
    const { value, done } = await reader.read();
    if (done) return;
    lastByte = Date.now();
    buffer += value;
    const events = buffer.split("\n\n");
    buffer = events.pop()!;
    for (const e of events) if (e.startsWith("data: ")) got(JSON.parse(e.slice(6)));
  }
}

/** In the cloud nothing runs between two changes, and only a WebSocket can stay open meanwhile. */
async function overSocket(signal: AbortSignal, got: (batch: Batch) => void) {
  // It says if the plan is a different one by now.
  const url = `${(server.url || location.origin).replace(/^http/, "ws")}/api/events?since=${cursor}&plan=${store.me!.plan}`;
  // It can't send headers. The desktop app has no cookie, so its token goes where the protocols are.
  const ws = (socket = new WebSocket(url, server.token ? ["noteheim", server.token] : []));
  const mine = (ping = () => ws.readyState === ws.OPEN && (ws.send("ping"), true));
  const timer = setInterval(mine, PING);
  let opened = false;
  try {
    await new Promise<void>((resolve, reject) => {
      signal.addEventListener("abort", () => resolve());
      ws.onopen = () => (opened = true);
      ws.onmessage = ({ data }) => {
        lastByte = Date.now();
        if (signal.aborted || data === "pong") return;
        try {
          const m = JSON.parse(data);
          if (m.messages) got(m);
          else if (m.lists) (store.lists = m.lists, void listed());
          else if (m.polls) polled(m.polls);
          if (m.watch || m.live) heard(m);
          if (m.more) ws.send("more");
          if (m.limit) warn(m.limit.kind, m.limit.left, m.limit.until);
          if (m.removed) store.markRemoved(m.removed);
          if (m.plan) {
            store.me = { ...store.me!, plan: m.plan };
            store.snapshot();
          }
          if (m.removed || m.plan) retryBig();
        } catch (e) {
          reject(e);
        }
      };
      ws.onclose = ({ code, reason }) => {
        if (code < 4400) return resolve();
        reject(refusal(code - 4000, reason.startsWith("{") ? reason : JSON.stringify({ error: reason })));
      };
    });
  } finally {
    clearInterval(timer);
    if (ping === mine) ping = () => false;
    ws.close();
  }
  // Browsers don't say why a connection was refused, for example by Cloudflare before it reached the server.
  if (!opened && !signal.aborted) await api("GET", "/api/me");
}

let arrived: Message[] = [];
const sent = new Map<number, Op>();
let showing = 0;
const moving = () => store.outbox.some((o) => o.moved);

/**
 * While the notes of a device move to its new account, the screen changes only once a second. Every change takes longer
 * the more notes there are, so with 100,000 of them it would take hours to do it for each one.
 */
function show(messages: Message[]) {
  if (!moving()) return store.merge(messages);
  for (const m of messages) arrived.push(m);
  showing ||= window.setTimeout(showNow, 1000);
}
function done(op: Op) {
  if (!moving()) return dequeue([op], store.local);
  sent.set(op.n, op);
  showing ||= window.setTimeout(showNow, 1000);
}
function showNow() {
  const [messages, ops] = [arrived, [...sent.values()]];
  forgetShowing();
  store.merge(messages);
  if (ops.length) dequeue(ops, store.local);
}
function forgetShowing() {
  clearTimeout(showing);
  showing = 0;
  arrived = [];
  sent.clear();
}

const UNREADABLE = "This note can't be decrypted.";
function open({ data, ...m }: WireMessage): Message {
  let message: Message = { ...m, body: "", files: [] };
  try {
    if (data) message = { ...m, ...notes!.open(m.id, data) };
  } catch {
    message.body = UNREADABLE;
  }
  reminders.track(message);
  return message;
}

function receive(batch: Batch) {
  if (batch.reset) {
    // The server's database is older than ours (restored from a backup). Unsent changes are kept.
    cursor = 0;
    arrived = [];
    store.reset();
    void db.clear(["messages", "meta"]);
    return;
  }
  cursor = batch.cursor;
  const messages = batch.messages.map(open);
  show(messages);
  // Messages and cursor are stored together: the cursor never points past something we don't have.
  if (messages.length) void db.saveMessages(messages, { cursor });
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
function addPreviews(messages: Message[]) {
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

async function improve(m: Message, mine: typeof notes) {
  if (!mine) {
    const next = { ...m, seq: m.seq! + 1 };
    if (await db.replaceMessage(next)) store.merge([next]);
    return;
  }
  // The server ignores it if the note has changed in the meantime. The result arrives through the stream.
  const data = mine.seal(m.id, { body: m.body, files: m.files, preview: m.preview, remind_at: m.remind_at });
  await api("PATCH", `/api/messages/${m.id}`, { data, seq: m.seq, push_at: await reminders.pushAt(future(m.remind_at)) });
}

/** A sound that was sent without a waveform, by an older version, gets one for all devices from the first one that plays it. */
export function addWaveform(id: string, f: FileInfo) {
  if (f.waveform || f.size > 50e6 || tried.has(f.id)) return;
  tried.add(f.id);
  const mine = notes;
  previews = previews.then(async () => {
    const found = await measure((await localFile(f.id))?.file ?? (await loadFile(f)));
    const m = store.messages.find((m) => m.id === id) ?? (await db.getMessage(id));
    if (!found.waveform || !m || m.deleted || mine !== notes) return;
    await improve({ ...m, files: m.files.map((x) => (x.id === f.id ? { ...x, ...found } : x)) }, mine);
  }).catch(() => {});
}

/** Links that arrived with the history, or whose page couldn't be reached the last time. */
let checkedOld = false;
async function addOldPreviews() {
  if (!fetchPreview || checkedOld || !store.complete) return;
  checkedOld = true;
  addPreviews((await db.allMessages()) ?? []);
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
      if (!(await db.saveMessages(messages, { oldest: before, complete: !page.more }))) store.merge(messages, true);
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

/** Every new connection counts in the cloud, and the answer to a ping doesn't. So only a dead one is replaced. */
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
  } else if (Date.now() - hiddenAt > 1000) void (server.cloud ? check(resume) : resume());
});
addEventListener("pageshow", (e) => e.persisted && resume());
addEventListener("online", resume);
setInterval(() => {
  if (!running || Date.now() - lastByte <= (server.cloud ? CLOUD_SILENCE : SILENCE)) return;
  // Not resume(), which would also cut short a wait for the next day.
  const dead = () => stream?.abort("silence");
  // A computer that slept was silent too, but its connection may still work.
  void (server.cloud ? check(dead) : dead());
}, 5000);

/** Called when the server no longer knows this device. */
let onSignedOut = () => {};
export const setSignedOutHandler = (f: () => void) => (onSignedOut = f);
function signedOut(e: unknown) {
  if (!(e instanceof ApiError && e.status === 401)) return false;
  running = false;
  store.online = false;
  onSignedOut();
  return true;
}

export async function stop() {
  running = checkedOld = store.online = false;
  forgetShowing();
  stream?.abort("stop");
  for (const a of aborts.values()) a.abort();
  wake();
  store.me = null;
  setKey("");
  reminders.forget();
  localStorage.removeItem("live");
  localStorage.removeItem("snippet");
  localStorage.removeItem("transcribe");
  store.outbox = [];
  store.reset();
  await db.clear();
  if ("caches" in window) for (const k of await caches.keys()) if (k.startsWith("media")) await caches.delete(k);
}

/* ---------- Sending ---------- */

let lastN = 0;
const nextN = () => (lastN = Math.max(lastN + 1, Date.now() * 1000 + Math.floor(Math.random() * 1000)));
function enqueue(op: Omit<Op, "n" | "created_at">) {
  const full: Op = { ...op, n: nextN(), created_at: Date.now() };
  store.fresh.add(full.n);
  store.outbox = [...store.outbox, full];
  store.snapshot();
  void db.putOp(full);
  pump(full.lane);
}

function dequeue(ops: Op[], keepFiles = false) {
  const gone = new Set(ops.map((o) => o.n));
  store.outbox = store.outbox.filter((o) => !gone.has(o.n));
  for (const f of ops.flatMap((o) => o.files)) {
    uploads.delete(f.id);
    delete store.progress[f.id];
  }
  store.snapshot();
  void db.removeOps(ops, keepFiles);
}

export function send(body: string, prepared: Prepared[] = [], id = uuid()) {
  const files: FileInfo[] = prepared.map(({ file, thumb, info }) => {
    uploads.set(info.id, { file, thumb });
    if (file.size <= COPY_LIMIT) void db.putUpload(info.id, { file, thumb });
    return info;
  });
  if (!body && !files.length) return;
  enqueue({ kind: "create", id, body, files, lane: files.length ? "upload" : "text" });
  return id;
}

export function edit(id: string, body: string) {
  // A change to a message that is still being sent has to wait for it, in the same lane.
  enqueue({ kind: "edit", id, body, files: [], lane: store.pending(id)?.lane ?? "text" });
}

/** A change of a checklist or a snippet from `base`. It isn't marked as edited, because every tick is one. */
export function editList(id: string, base: string, body: string) {
  const ops = store.outbox.filter((o) => o.id === id);
  const last = ops.at(-1);
  // Two that are waiting become one. Not when the first one is on its way, because the server may have it already.
  const joined = last?.base !== undefined && last.body === base && (ops.length > 1 || !aborts.has(id));
  if (joined) dequeue([last]);
  enqueue({ kind: "edit", quiet: true, id, base: joined ? last.base : base, body, files: [], lane: store.pending(id)?.lane ?? "text" });
}

/** What somebody has written in a snippet and what isn't in the outbox yet. It comes back if the app or the phone dies. */
export interface Draft {
  id: string;
  /** Null for a new one. */
  base: string | null;
  body: string;
}
let dropping = 0;
export function keepDraft(draft: Draft) {
  clearTimeout(dropping);
  try {
    localStorage.setItem("snippet", JSON.stringify(draft));
  } catch {
    // Storage full. It's still saved every few seconds.
  }
}
/** Not right away: what is in the outbox needs a moment to get to the disk. */
export function dropDraft() {
  clearTimeout(dropping);
  dropping = window.setTimeout(() => localStorage.removeItem("snippet"), 1000);
}
async function takeDraft() {
  const draft: Draft | null = JSON.parse(localStorage.getItem("snippet") ?? "null");
  if (!draft) return;
  const known = store.visible.some((m) => m.id === draft.id) || (await db.getMessage(draft.id));
  if (draft.base !== null) editList(draft.id, draft.base, draft.body);
  else if (!known) send(draft.body, [], draft.id);
  dropDraft();
}

/** Something the app has found out about a note, see Op.quiet. */
export function amend(id: string, body: string) {
  dequeue(store.outbox.filter((o) => o.id === id && o.quiet)); // only the newest counts
  enqueue({ kind: "edit", quiet: true, id, body, files: [], lane: store.pending(id)?.lane ?? "text" });
}

/** Null removes the reminder. */
export function remind(id: string, remind_at: number | null) {
  enqueue({ kind: "remind", id, body: "", files: [], remind_at, lane: store.pending(id)?.lane ?? "text" });
}

export function remove(id: string) {
  aborts.get(id)?.abort();
  dequeue(store.outbox.filter((o) => o.id === id));
  // Sent even if the message never left this device: the request may already have been on its way.
  enqueue({ kind: "delete", id, body: "", files: [], lane: "text" });
}

export function retry(...ids: string[]) {
  store.outbox = store.outbox.map((o) => (ids.includes(o.id) ? { ...o, error: undefined, need: undefined, big: undefined } : o));
  for (const o of store.outbox) if (ids.includes(o.id)) void db.putOp(o);
  pump("text");
  pump("upload");
}

/** There is a new plan or more space. */
export const retryBig = () => retry(...store.outbox.filter((o) => o.need || o.big).map((o) => o.id));

/** The original of a file that is not on the server yet. */
export const localFile = (id: string) => uploads.get(id) ?? db.getUpload(id);

const busy = new Set<Op["lane"]>();
/** What is written while the notes of a device move to an account goes before them, because they can take weeks in the cloud. */
function next(lane: Op["lane"]) {
  const ready = (o: Op) => o.lane === lane && !sent.has(o.n) && !store.stuck(o.id);
  const written = moving() ? store.outbox.slice(store.outbox.findLastIndex((o) => o.moved) + 1) : [];
  return written.find((o) => o.kind === "create" && ready(o)) ?? store.outbox.find(ready);
}

async function pump(lane: Op["lane"]) {
  if (busy.has(lane) || !running) return;
  busy.add(lane);
  try {
    for (let attempt = 0; running; ) {
      const op = next(lane);
      if (!op) return;
      const abort = new AbortController();
      aborts.set(op.id, abort);
      try {
        await deliver(op, abort.signal);
        done(op);
        attempt = 0;
      } catch (e) {
        if (abort.signal.aborted) continue; // deleted while sending
        if (signedOut(e)) return;
        // Anything but a clear refusal by the server is worth repeating. Repeats are harmless.
        const refused = e instanceof ApiError && ([400, 403, 404, 413, 507].includes(e.status) || e.status === 410);
        if (!refused) await pause(until(e) ?? backoff(attempt++));
        // Nobody loses what they have written for minutes. In a note that is gone there is nothing to try again though.
        else if (op.kind !== "create" && !(op.base !== undefined && isSnippet(op.body) && e.status !== 404)) {
          dequeue([op]);
          if (op.kind === "remind") ui.say("The reminder couldn't be saved");
          if (op.base !== undefined) ui.say(`The ${isSnippet(op.body) ? "snippet" : "checklist"} couldn't be saved. ${e.message}`);
        }
        else fail(op, e);
      } finally {
        aborts.delete(op.id);
      }
    }
  } finally {
    busy.delete(lane);
  }
}

function fail(op: Op, { message, extra }: ApiError) {
  const failed: Op = { ...op, error: message, ...(extra.full && { need: extra.need }), ...(extra.big && { big: true }) };
  if (extra.full && !document.hidden && !document.querySelector("dialog[open]")) ui.full = true;
  store.outbox = store.outbox.map((o) => (o.n === op.n ? failed : o));
  void db.putOp(failed);
}

async function deliver(op: Op, signal: AbortSignal) {
  if (store.local) return settle(op);
  const path = `/api/messages/${op.id}`;
  if (op.kind === "delete") {
    const m = store.messages.find((m) => m.id === op.id) ?? (await db.getMessage(op.id));
    await api("DELETE", future(m?.remind_at) ? `${path}?wake=1` : path);
    // The tombstone arrives through the stream. Hide the message now, so it can't flash up in between.
    store.hide(op.id);
    return;
  }
  if (op.kind !== "create") {
    await change(op);
    return void listed(op.id);
  }
  const { files } = op;
  for (const f of files) {
    const upload = await localFile(f.id);
    if (!upload) throw new ApiError(410, "The app was closed before this file was sent. Please add it again.");
    await sendFile(f, upload, signal, (part) => (store.progress[f.id] = part));
  }
  // The file is up. Notes written before it go first, so they stay above it, unless they are stuck.
  const earlier = () => op.lane === "upload" && !op.moved && store.outbox.some((o) => o.lane === "text" && o.n < op.n && !o.error);
  for (let i = 0; i < 100 && earlier() && !signal.aborted; i++) await new Promise((r) => setTimeout(r, 100));
  signal.throwIfAborted();
  const data = notes!.seal(op.id, { body: op.body, files, preview: preview(op.body, files) });
  await keep(await api<WireMessage>("PUT", path, { data, files: files.map((f) => f.id), created_at: op.moved && op.created_at }));
}

const preview = (body: string, files: FileInfo[]) => (!files.length && onlyLink(body) ? { title: "", description: "" } : null);
const future = (at?: number | null) => (at && at > Date.now() ? at : null);

/** Shown before the operation leaves the outbox, so the bubble never disappears for a frame. */
async function keep(m: WireMessage) {
  const saved = open(m);
  show([saved]);
  await db.saveMessages([saved]);
  return saved;
}

/** Everything in a note is encrypted together, so the parts that stay the same have to be sent again. */
export async function change(op: Op) {
  let m = store.messages.find((m) => m.id === op.id) ?? (await db.getMessage(op.id));
  if (!m) throw new ApiError(404, "This note no longer exists.");
  const edited = op.kind === "edit";
  while (!m.deleted) {
    if (op.quiet && written(m.body, op) === m.body) break; // somebody has written something in the meantime
    if (m.files.some((f) => !f.key)) throw new Error("The server is still encrypting this note from version 0.1");
    if (!edited && m.body === UNREADABLE) throw new ApiError(400, UNREADABLE); // would replace what is there
    const { files } = m;
    const body = written(m.body, op);
    const content = edited
      ? { body, files, preview: preview(body, files), remind_at: m.remind_at }
      : { body: m.body, files, preview: m.preview, remind_at: op.remind_at };
    const data = notes!.seal(op.id, content);
    // `wake`: closed phones have to know about the change now, because they set their own alarm.
    // A new reminder is sent even if it's due already, because this device may have been offline until now.
    const push_at = await reminders.pushAt(edited ? future(m.remind_at) : op.remind_at);
    // What is behind its public link goes along, so the server has to be asked only once.
    const link = store.lists.find((l) => l.id === op.id && l.seq && l.seq === m!.seq);
    const copy = link && fitsLink(content.body) ? { data: lock(shareKey(key, op.id)).seal({ body: content.body, note: content.body }), version: link.version } : undefined;
    const { linked, ...now }: WireMessage & { linked?: typeof link } = await api("PATCH", `/api/messages/${op.id}`, { data, seq: m.seq, edited: edited && !op.quiet, push_at, wake: !edited || !!future(m.remind_at), copy });
    if (linked) store.lists = store.lists.map((l) => (l.id === op.id ? linked : l));
    m = await keep(now);
    if (now.data === data) break;
    // Another device has changed the note in the meantime. Again, with what it says now.
  }
  // The public link to a live location ends with it. There may be none, or the server is older than such links.
  if (op.quiet && parsePlace(op.body)?.live) await api("DELETE", `/api/messages/${op.id}/share`).catch((e) => { if (!(e instanceof ApiError && [404, 405].includes(e.status))) throw e; });
  return m;
}

/* ---------- Without a server ---------- */

/** This device has the only copy, so a change is done once it is stored here. Repeating it is harmless, like with a server. */
async function settle(op: Op) {
  const old = await db.getMessage(op.id);
  if (op.kind === "delete") {
    if (old && !(await db.removeMessage(old))) throw new Error("The note couldn't be deleted");
    store.hide(op.id);
    if (old) reminders.track({ ...old, deleted: true });
    return;
  }
  if (op.kind === "create" ? old : !old) return; // done already, or deleted
  let m: Message;
  if (op.kind === "create") {
    for (const { id } of op.files) {
      const upload = uploads.get(id);
      if (upload) await db.putUpload(id, upload); // also the big ones, which would otherwise be sent from the original
      if (!(await db.getUpload(id))) throw new ApiError(507, "This file couldn't be stored. There may not be enough space on this device.");
    }
    // Two notes never have the same time, otherwise loadOlder() could skip one of them.
    const created_at = op.moved ? op.created_at : Math.max(op.created_at, (store.messages.at(-1)?.created_at ?? 0) + 1);
    m = { id: op.id, body: op.body, created_at, edited_at: null, deleted: false, seq: 1, files: op.files, preview: preview(op.body, op.files) };
  } else {
    m = { ...old!, seq: old!.seq! + 1 };
    if (op.kind === "remind") m.remind_at = op.remind_at;
    else {
      const body = written(m.body, op);
      Object.assign(m, { body, ...(!op.quiet && { edited_at: op.created_at }), ...(body !== m.body && { preview: preview(body, m.files) }) });
    }
  }
  if (!running) throw new Error("moveToOutbox() may not see it anymore"); // the note stays in the outbox
  if (!(await db.saveMessages([m]))) throw new Error("The note couldn't be stored");
  show([m]);
  reminders.track(m);
  addPreviews([m]);
}

/**
 * Without a server nothing tells the other tabs of a browser about a change, only the snapshot that every change writes.
 * When one of them gets an account or deletes everything, the others start again. They would keep writing notes that are never sent.
 */
addEventListener("storage", async (e) => {
  if (e.key !== "snapshot") return;
  const [mine, theirs] = [store.me?.id, (JSON.parse(e.newValue ?? "null") as { me: Me } | null)?.me.id];
  if (mine !== 0 && theirs !== 0) return;
  if (mine !== theirs) {
    store.me = null; // otherwise this tab writes its own snapshot over the new one while it closes
    return location.reload();
  }
  await store.load();
  void reminders.load();
});

/**
 * This device got a server. All its notes go back to the outbox, which sends them. If the app is closed before the
 * sign-in is complete, it starts without a server again and settle() puts them back.
 */
export async function moveToOutbox() {
  running = false;
  showNow();
  wake();
  const messages = await db.allMessages();
  const ops = (messages ?? []).flatMap((m): Op[] => {
    const lane = m.files.length ? "upload" : "text";
    const create: Op = { n: nextN(), kind: "create", id: m.id, body: m.body, files: m.files, lane, created_at: m.created_at, moved: true };
    // Other devices would ring again for the ones that are over.
    if (!future(m.remind_at)) return [create];
    return [create, { n: nextN(), kind: "remind", id: m.id, body: "", files: [], remind_at: m.remind_at, lane, created_at: Date.now() }];
  });
  if (!messages || !(await db.toOutbox(ops))) {
    void start(store.me!);
    throw new ApiError(0, "Your notes couldn't be prepared for sending. There may not be enough space on this device.");
  }
  checkedOld = store.online = false;
  tried.clear(); // the versions are counted by the server from now on
  store.messages = [];
}
