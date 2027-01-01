import { key, notes } from "./account";
import { alone, gtk } from "./platform";
import { api, ApiError, refused, uuid, type Refusal } from "./api";
import { shareKey } from "./crypto";
import * as db from "./db";
import { parsePlace, written } from "./geo";
import { lock } from "./guest.svelte";
import type { Prepared, Shape } from "./media";
import * as reminders from "./reminders";
import { fitsLink, isSnippet } from "./snippet";
import { store } from "./store.svelte";
import { addPreviews, backoff, cursor, future, halt, listed, open, pause, pushAt, running, signedOut, start, tab, UNREADABLE, until } from "./sync";
import { onlyLink } from "./text";
import type { FileInfo, Me, Message, Op, WireMessage } from "./types";
import { ui } from "./ui.svelte";
import { sendFile } from "./upload";

/** What this device has changed and the server doesn't know yet. sync.ts does the other direction. */

/** Bigger files are uploaded from the original instead of being copied into browser storage first. */
const COPY_LIMIT = 200 * 1024 * 1024;
/** So many texts go in one request. */
const BATCH = 200;
/** And so many bytes. A proxy in front of the server may allow less, usually a megabyte. */
let most = 900_000;
/** What is sent this long appears on the screen at once. Every change of it takes longer the more notes there are, and a device that gets an account can have 100,000 of them to send. */
const WAVE = 1000;

const uploads = new Map<string, db.Upload>();
/** What is on its way, by the number of the operation. A note can be deleted in one lane while it is still compressed in the other. */
export const aborts = new Map<number, AbortController>();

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

/** `shrink`: what a video is compressed to first. */
export type Outgoing = Prepared & { shrink?: Shape };

export function send(body: string, prepared: Outgoing[] = [], id = uuid()) {
  const files: FileInfo[] = prepared.map(({ file, thumb, info, shrink }) => {
    const upload = { file, thumb, shrink };
    uploads.set(info.id, upload);
    if (file.size <= COPY_LIMIT) void db.putUpload(info.id, upload);
    return info;
  });
  if (!body && !files.length) return;
  enqueue({ kind: "create", id, body, files, lane: files.length ? "upload" : "text" });
  return id;
}

/** Somebody has written `body` in a note that said `base`. */
export function edit(id: string, base: string, body: string) {
  dequeue(store.outbox.filter((o) => o.id === id && o.kind === "edit" && !o.quiet && o.error)); // what was refused would stay in the way
  // A change to a message that is still being sent has to wait for it, in the same lane.
  enqueue({ kind: "edit", id, base, body, files: [], lane: store.pending(id)?.lane ?? "text" });
}

/** A change of a checklist or a snippet from `base`. It isn't marked as edited, because every tick is one. */
export function editList(id: string, base: string, body: string) {
  const ops = store.outbox.filter((o) => o.id === id);
  const last = ops.at(-1);
  // Two that are waiting become one. Not when the first one is on its way, because the server may have it already.
  const joined = last?.quiet && last.base !== undefined && last.body === base && !aborts.has(last.n);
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
export async function takeDraft() {
  const draft: Draft | null = JSON.parse(localStorage.getItem("snippet") ?? "null");
  if (!draft) return;
  const known = store.notes.some((m) => m.id === draft.id) || (await db.getMessage(draft.id));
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
  const m = store.messages.find((m) => m.id === id);
  if (m) reminders.follow(m);
  enqueue({ kind: "remind", id, body: "", files: [], remind_at, lane: store.pending(id)?.lane ?? "text" });
}

export function pin(id: string, on: boolean) {
  enqueue({ kind: "pin", id, body: "", files: [], pinned_at: on ? Date.now() : null, lane: store.pending(id)?.lane ?? "text" });
  store.track(store.messages.filter((m) => m.id === id));
}

/** Into the archive, or back to the chat. */
export function archive(ids: string[], on: boolean) {
  for (const id of ids) enqueue({ kind: "archive", id, body: "", files: [], archived_at: on ? Date.now() : null, lane: store.pending(id)?.lane ?? "text" });
  const what = ids.length === 1 ? "Message" : `${ids.length} messages`;
  ui.say(on ? `${what} archived, search can open the archive` : `${what} moved back to the chat`);
}

export function remove(id: string) {
  const ops = store.outbox.filter((o) => o.id === id);
  for (const o of ops) aborts.get(o.n)?.abort();
  dequeue(ops);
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

/** Everything that can go now. New texts go together, everything else alone. */
function next(lane: Op["lane"]) {
  const ready = store.outbox.filter((o) => o.lane === lane && !store.stuck(o.id));
  if (store.local) return ready;
  // The notes that this device had before it got an account can take weeks in the cloud, so they are the last.
  const mine = ready.filter((o) => !store.pending(o.id)!.moved);
  const first = mine.length ? mine : ready;
  const texts = first.filter((o) => lane === "text" && o.kind === "create");
  return texts.length ? texts : first.slice(0, 1);
}

export async function pump(lane: Op["lane"]) {
  if (busy.has(lane) || !running) return;
  busy.add(lane);
  try {
    for (let attempt = 0; running; ) {
      const ops = next(lane);
      if (!ops.length) return;
      const [saved, sent, lost]: [Message[], Op[], [Op, ApiError][]] = [[], [], []];
      const end = performance.now() + WAVE;
      let problem: unknown;
      for (let at = 0; at < ops.length && running && !problem && performance.now() < end; ) {
        const some = store.local || ops[at].kind !== "create" || lane === "upload" ? [ops[at]] : batch(ops, at);
        at += some.length;
        const together = some.filter((o) => store.waits(o)); // it may have been deleted since the wave began
        if (!together.length) continue;
        for (const o of together) aborts.set(o.n, new AbortController());
        const errors = await deliver(together, saved);
        together.forEach((op, i) => {
          const e = errors[i];
          const { aborted } = aborts.get(op.n)!.signal;
          aborts.delete(op.n);
          if (!e) sent.push(op);
          else if (aborted) return; // deleted while sending
          // Anything but a clear refusal by the server is worth repeating. Repeats are harmless.
          else if (e instanceof ApiError && [400, 403, 404, 410, 413, 507].includes(e.status)) lost.push([op, e]);
          else problem ??= e;
        });
      }
      if (!running && !store.local) return; // signed out
      if (saved.length && !store.local) await db.saveMessages(saved, { cursor });
      // Shown before the operation leaves the outbox, so the bubble never disappears for a frame.
      store.merge(saved);
      if (sent.length) dequeue(sent, store.local);
      if (lost.length) refuse(lost);
      if (sent.length) attempt = 0;
      if (!problem) continue;
      if (signedOut(problem)) return;
      await pause(until(problem) ?? backoff(attempt++));
    }
  } finally {
    busy.delete(lane);
  }
}

function refuse(lost: [Op, ApiError][]) {
  const failed = new Map<number, Op>();
  for (const [op, { message, status, extra }] of lost) {
    // Nobody loses what they have written for minutes. In a note that is gone there is nothing to try again though.
    const typed = op.kind === "edit" && !op.quiet;
    if (op.kind === "create" || ((typed || (op.base !== undefined && isSnippet(op.body))) && status !== 404)) {
      failed.set(op.n, { ...op, error: message, ...(extra.full && { need: extra.need }), ...(extra.big && { big: true }) });
      if (extra.full && !document.hidden && !document.querySelector("dialog[open]")) ui.full = true;
      continue;
    }
    if (typed) {
      const changes = store.outbox.filter((o) => o.id === op.id);
      const { body } = changes.findLast((o) => o.kind === "edit")!;
      dequeue(changes);
      if (body) ui.say("This note was deleted on another device. What you wrote is a new note.", 8000);
      send(body);
      continue;
    }
    dequeue([op]);
    if (op.kind === "remind") ui.say("The reminder couldn't be saved");
    if (op.kind === "pin") ui.say(`The message couldn't be ${op.pinned_at ? "" : "un"}pinned`);
    if (op.kind === "archive") ui.say(op.archived_at ? "The message couldn't be archived" : "The message couldn't be moved back to the chat");
    if (op.base !== undefined) ui.say(`The ${isSnippet(op.body) ? "snippet" : "checklist"} couldn't be saved. ${message}`);
  }
  if (!failed.size) return;
  store.outbox = store.outbox.map((o) => failed.get(o.n) ?? o);
  for (const o of failed.values()) void db.putOp(o);
}

/** As many of the texts as fit into one request. */
function batch(ops: Op[], from: number) {
  let size = 0;
  let to = from;
  // A letter can have three bytes, and in Base64 that's four.
  while (to < ops.length && to - from < BATCH && (size += ops[to].body.length * 4 + 300) < most) to++;
  return ops.slice(from, Math.max(to, from + 1));
}

/** Either new texts or a single change. Returns an error for each one that the server doesn't have now. */
async function deliver(ops: Op[], saved: Message[]): Promise<unknown[]> {
  const [op] = ops;
  try {
    if (store.local) {
      const m = await settle(op);
      if (m) saved.push(m);
    } else if (op.kind === "create") {
      if (op.files.length) await upload(op, aborts.get(op.n)!.signal);
      return await create(ops, saved);
    } else if (op.kind === "delete") {
      const m = store.messages.find((m) => m.id === op.id) ?? (await db.getMessage(op.id));
      await api("DELETE", `/api/messages/${op.id}${future(m?.remind_at) ? "?wake=1" : ""}`);
      // The tombstone arrives through the socket. Hide the message now, so it can't flash up in between.
      store.hide(op.id);
    } else {
      await change(op);
      void listed(op.id);
    }
    return [undefined];
  } catch (e) {
    return ops.map(() => e);
  }
}

/**
 * Compresses the videos of a new note. All of it happens before the first byte is sent: the server may have a part of the
 * file already when this is repeated, and that has to be a part of the same one. So only one tab may do it.
 */
async function compress(op: Op, signal: AbortSignal) {
  for (const { id, silent } of op.files) {
    const known = await localFile(id);
    if (!known?.shrink && !known?.made) continue;
    await alone(`video ${id}`, async () => {
      let file = (!known.made && (await db.getUpload(id))) || known; // another tab may have done it
      if (file.shrink) {
        store.compressing = id;
        try {
          file = await smaller(file, silent, signal, (part) => (store.progress[id] = part));
          signal.throwIfAborted();
          uploads.set(id, file);
          if (file.file.size <= COPY_LIMIT) await db.putUpload(id, file);
        } finally {
          store.compressing = "";
          delete store.progress[id];
        }
      }
      signal.throwIfAborted();
      op.files = op.files.map((f) => (f.id === id ? { ...f, ...file.made } : f));
      store.outbox = [...store.outbox];
      store.snapshot();
      await db.putOp(op);
    });
  }
}

/** The same video compressed, or as it was when that doesn't work or doesn't help. */
async function smaller({ file: blob, thumb, shrink }: db.Upload, silent = false, signal: AbortSignal, progress: (part: number) => void): Promise<db.Upload> {
  const from = blob instanceof File ? blob : new File([blob], "video", { type: blob.type });
  const { native, width, height } = shrink!;
  let to: File | null = null;
  try {
    // When it's stopped, the next note doesn't wait for what the encoder still has to do.
    const stopped = new Promise<never>((_, no) => signal.addEventListener("abort", () => no(signal.reason), { once: true }));
    const inPage = async () => (await import("./video")).shrink(from, shrink!, signal, progress);
    // WebKitGTK writes a bad picture twice a second and stands still meanwhile. It's only for when the app can't do it.
    const inApp = async () => (await import("./convert")).convert(from, shrink!, silent, signal, progress);
    const work = gtk ? inApp().catch((e) => (native || signal.aborted ? Promise.reject(e) : inPage())) : inPage();
    to = await Promise.race([work, stopped]);
  } catch (e) {
    signal.throwIfAborted();
    console.warn("The video couldn't be compressed", e);
  }
  if (to && (native || to.size < from.size)) return { file: to, thumb, made: { name: to.name, mime: to.type, size: to.size, width, height } };
  // Without a size it's a file and not a video.
  return { file: blob, thumb, made: native ? { width: null, height: null } : {} };
}

async function upload(op: Op, signal: AbortSignal) {
  await compress(op, signal);
  for (const f of op.files) {
    const file = await localFile(f.id);
    if (!file) throw new ApiError(410, "The app was closed before this file was sent. Please add it again.");
    await sendFile(f, file, signal, (part) => (store.progress[f.id] = part));
  }
  // The file is up. Notes written before it go first, so they stay above it, unless they are stuck.
  const earlier = () => !op.moved && store.outbox.some((o) => o.lane === "text" && o.n < op.n && !o.error && !o.moved);
  for (let i = 0; i < 100 && earlier() && !signal.aborted; i++) await new Promise((r) => setTimeout(r, 100));
  signal.throwIfAborted();
}

async function create(ops: Op[], saved: Message[]): Promise<unknown[]> {
  const contents = ops.map(({ body, files }) => ({ body, files, preview: preview(body, files) }));
  const messages = ops.map((o, i) => ({ id: o.id, data: notes!.seal(o.id, contents[i]), files: o.files.length ? o.files.map((f) => f.id) : undefined, created_at: o.moved && o.created_at }));
  let answers: (WireMessage & Refusal & { status?: number })[];
  try {
    ({ messages: answers } = await api("PUT", "/api/messages", { messages, from: tab }));
  } catch (e) {
    // All of it was refused, probably because it's too much. Only a single note can be at fault itself.
    if (ops.length === 1 || !(e instanceof ApiError && [400, 413].includes(e.status))) throw e;
    if (e.status === 413) most = Math.max(most / 2, 10_000);
    const half = ops.length >> 1;
    return [...(await create(ops.slice(0, half), saved)), ...(await create(ops.slice(half), saved))];
  }
  return answers.map((a, i) => {
    if (a.status) return refused(a.status, a);
    if (a.data !== undefined || a.deleted) return void saved.push(open(a)); // it was sent before
    const m = { ...a, ...contents[i] };
    reminders.track(m);
    saved.push(m);
    addPreviews([m]);
  });
}

const preview = (body: string, files: FileInfo[]) => (!files.length && onlyLink(body) ? { title: "", description: "" } : null);

/** Everything in a note is encrypted together, so the parts that stay the same have to be sent again. */
export async function change(op: Op) {
  const known = store.messages.find((m) => m.id === op.id) ?? (await db.getMessage(op.id));
  if (!known) throw new ApiError(404, "This note no longer exists.");
  let m: Message = known;
  const edited = op.kind === "edit";
  const reminded = op.kind === "remind";
  for (let saved = false; !saved && !m.deleted; ) {
    if (op.quiet && written(m.body, op) === m.body) break; // somebody has written something in the meantime
    if (!edited && m.body === UNREADABLE) throw new ApiError(400, UNREADABLE); // would replace what is there
    const { files } = m;
    const body = written(m.body, op);
    const content: Pick<Message, "body" | "files" | "preview" | "remind_at" | "pinned_at" | "archived_at"> = {
      body,
      files,
      preview: edited ? preview(body, files) : m.preview,
      remind_at: reminded ? op.remind_at : m.remind_at,
      pinned_at: op.kind === "pin" ? op.pinned_at : m.pinned_at,
      archived_at: op.kind === "archive" ? op.archived_at : m.archived_at,
    };
    // What is behind its public link goes along, so the server has to be asked only once.
    const link = store.lists.find((l) => l.id === op.id && l.seq && l.seq === m!.seq);
    const { linked, ...now }: WireMessage & { linked?: typeof link } = await api("PATCH", `/api/messages/${op.id}`, {
      data: notes!.seal(op.id, content),
      seq: m.seq,
      edited: edited && !op.quiet,
      // A new reminder is sent even if it's due already, because this device may have been offline until now.
      push_at: await pushAt(reminded ? op.remind_at : future(m.remind_at)),
      // Closed phones have to know about the change now, because they set their own alarm.
      wake: reminded || (edited && !!future(m.remind_at)),
      copy: link && fitsLink(content.body) ? { data: lock(shareKey(key, op.id)).seal({ body: content.body, note: content.body }), version: link.version } : undefined,
      // The public link to a live location ends with it.
      unlink: (op.quiet && !!parsePlace(op.body)?.live) || undefined,
      // Only what is in the outbox is sent again if the app is closed before the answer is stored.
      from: op.n ? tab : undefined,
    });
    // Somebody with the link may have been faster than this answer.
    if (linked) store.lists = store.lists.map((l) => (l.id === op.id && l.version <= linked.version ? linked : l));
    saved = now.data === undefined && !now.deleted;
    // Otherwise another device has changed the note in the meantime. Again, with what it says now.
    m = saved ? { ...now, ...content } : open(now);
    if (saved) reminders.track(m);
    store.merge([m]);
    await db.saveMessages([m], op.n ? { cursor } : {});
  }
  if (m.deleted && edited && !op.quiet) throw new ApiError(404, "This note no longer exists.");
  addPreviews([m]);
  return m;
}

/* ---------- Without a server ---------- */

/** The time of the last note that was settled, which may not be on the screen yet. */
let newest = 0;

/** This device has the only copy, so a change is done once it is stored here. Repeating it is harmless, like with a server. */
async function settle(op: Op): Promise<Message | undefined> {
  const old = await db.getMessage(op.id);
  if (op.kind === "delete") {
    if (old && !(await db.removeMessage(old))) throw new Error("The note couldn't be deleted");
    store.hide(op.id);
    if (!old) return;
    const gone = { ...old, seq: old.seq! + 1, deleted: true };
    reminders.track(gone);
    return gone;
  }
  if (op.kind === "create" ? old : !old) return; // done already, or deleted
  let m: Message;
  if (op.kind === "create") {
    await compress(op, aborts.get(op.n)!.signal);
    for (const { id } of op.files) {
      const upload = uploads.get(id);
      if (upload) await db.putUpload(id, upload); // also the big ones, which would otherwise be sent from the original
      if (!(await db.getUpload(id))) throw new ApiError(507, "This file couldn't be stored. There may not be enough space on this device.");
    }
    // Two notes never have the same time, otherwise loadOlder() could skip one of them.
    const created_at = op.moved ? op.created_at : (newest = Math.max(op.created_at, newest + 1, (store.messages.at(-1)?.created_at ?? 0) + 1));
    m = { id: op.id, body: op.body, created_at, seq: 1, files: op.files, preview: preview(op.body, op.files) };
  } else {
    m = { ...old!, seq: old!.seq! + 1 };
    if (op.kind === "remind") m.remind_at = op.remind_at;
    else if (op.kind === "pin") m.pinned_at = op.pinned_at;
    else if (op.kind === "archive") m.archived_at = op.archived_at;
    else {
      const body = written(m.body, op);
      Object.assign(m, { body, ...(!op.quiet && { edited_at: op.created_at }), ...(body !== m.body && { preview: preview(body, m.files) }) });
    }
  }
  if (!running) throw new Error("moveToOutbox() may not see it anymore"); // the note stays in the outbox
  if (!(await db.saveMessages([m]))) throw new Error("The note couldn't be stored");
  reminders.track(m);
  addPreviews([m]);
  return m;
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
  halt();
  for (const a of aborts.values()) a.abort(); // compressing a video takes long, and it can start again
  while (busy.size) await new Promise((r) => setTimeout(r, 10)); // what is being settled has to be there, or still in the outbox
  const messages = await db.allMessages();
  const ops = (messages ?? []).flatMap((m): Op[] => {
    const lane = m.files.length ? "upload" : "text";
    const create: Op = { n: nextN(), kind: "create", id: m.id, body: m.body, files: m.files, lane, created_at: m.created_at, moved: true };
    const change = { id: m.id, body: "", files: [], lane, created_at: Date.now() } satisfies Partial<Op>;
    const ops: Op[] = [create];
    // Other devices would ring again for the ones that are over.
    if (future(m.remind_at)) ops.push({ ...change, n: nextN(), kind: "remind", remind_at: m.remind_at });
    if (m.pinned_at) ops.push({ ...change, n: nextN(), kind: "pin", pinned_at: m.pinned_at });
    if (m.archived_at) ops.push({ ...change, n: nextN(), kind: "archive", archived_at: m.archived_at });
    return ops;
  });
  if (!messages || !(await db.toOutbox(ops))) {
    void start(store.me!);
    throw new ApiError(0, "Your notes couldn't be prepared for sending. There may not be enough space on this device.");
  }
  store.messages = [];
}
