import { key } from "./account";
import { api, ApiError, server } from "./api";
import { Notes, shareKey } from "./crypto";
import * as db from "./db";
import { parsePlace } from "./geo";
import { lock, type Content } from "./guest.svelte";
import { formatList, lines, tidy } from "./list";
import { change } from "./outbox";
import { parsePoll } from "./poll";
import { fitsLink, isSnippet } from "./snippet";
import { store } from "./store.svelte";
import { setListHandler } from "./sync";
import type { FileInfo, Message } from "./types";

/**
 * Public links. The address is /s/<token>#<key>. Browsers never send what is after the #, so the server finds what the
 * link leads to and can't read it. Revoking makes it forget the token.
 * A checklist and a poll have one link to look and one to change it or to vote, everything else only the first one.
 */
export type Kind = "read" | "write";
export interface Links {
  read: string | null;
  write: string | null;
  /** The copy of a checklist or a snippet, null without a link. */
  data: string | null;
  version: number | null;
  /** Of the note that says the same, 0 after somebody with the link has changed the copy. */
  seq: number | null;
}
/** One of all the links. */
export interface Link {
  token: string;
  /** Newer apps may make others, which can only be revoked here. */
  kind: "file" | "place" | "note" | "poll" | (string & {});
  message_id: string;
  /** Null when the link leads to a note. */
  file_id: string | null;
  write: boolean;
  created_at: number;
}
export type Shareable = FileInfo | Message;
const isFile = (x: Shareable): x is FileInfo => "key" in x;
const path = (id: string) => `/api/links/${id}`;
const mine = (id: string) => lock(shareKey(key, id));
const keyFor = (x: Shareable) => (isFile(x) ? x.key : shareKey(key, x.id));

export const shareLink = (x: Shareable, token: string) => `${server.url || location.origin}/s/${token}#${keyFor(x)}`;
export const listLinks = () => api<Link[]>("GET", "/api/links");
export const getLinks = (id: string) => api<Links>("GET", path(id));

/** What it leads to is encrypted like a note, only with the key in the link. Only a poll isn't a copy. */
function content(x: Shareable) {
  if (isFile(x)) return { kind: "file", data: new Notes(x.key).seal("share", { body: "", files: [x] }) };
  const { id, body, seq } = x;
  const place = parsePlace(body);
  if (place) return { kind: "place", data: new Notes(keyFor(x)).seal("share", { body, files: [] }), until: place.live };
  return parsePoll(body) ? { kind: "poll" } : { kind: "note", data: mine(id).seal({ body, note: body }), seq };
}
export const createLink = (x: Shareable, kind: Kind) => api<Links>("PUT", `${path(x.id)}/${kind}`, content(x));

/** Without losing what was changed with it. The votes of a poll stay. */
export async function revokeLink(id: string, kind: Kind) {
  if (kind === "write" && store.lists.some((l) => l.id === id)) await bring(id);
  const last = await api<Links>("DELETE", `${path(id)}/${kind}`);
  if (last.seq === 0) await take(id, last.data!); // while it was being revoked
  return last;
}

/* ---------- Checklists and snippets ---------- */

/*
 * Whoever has a link can't read the note, only a copy of it that is encrypted with the key in the link. The devices of
 * the account keep both the same: what somebody has changed in the copy goes into the note, and what the note says goes into the copy.
 */

/** The note after the changes in a copy. Strangers have written it, so nothing but a checklist or a snippet gets out of it, whichever the note is. */
async function take(id: string, data: string) {
  let copy: Content;
  try {
    copy = mine(id).open(data);
  } catch {
    return saved(id); // the note replaces it
  }
  let { body } = copy;
  if (isSnippet((await saved(id))?.body ?? "")) {
    if (!isSnippet(body)) return saved(id);
  } else {
    const { title, rows } = lines(body);
    body = formatList(tidy({ title, rows: rows.map((r) => ({ ...r, done: !!r.done })) }));
  }
  return change({ n: 0, kind: "edit", quiet: true, id, base: copy.note, body, files: [], lane: "text", created_at: Date.now() });
}
const saved = async (id: string) => store.messages.find((m) => m.id === id) ?? (await db.getMessage(id));

/** Makes the note and its copy the same. Several devices can do it at once, only the first one changes something. */
async function bring(id: string) {
  let copy = await getLinks(id);
  while (copy.data) {
    const note = copy.seq ? await saved(id) : await take(id, copy.data);
    if (!note || note.deleted || copy.seq! >= note.seq! || !fitsLink(note.body)) break;
    try {
      copy = await api<Links>("PUT", path(id), { data: mine(id).seal({ body: note.body, note: note.body }), version: copy.version, seq: note.seq });
    } catch (e) {
      if (!(e instanceof ApiError && e.status === 409)) throw e;
      copy = e.extra as Links; // somebody was faster
    }
  }
  store.lists = store.lists.flatMap((l) => (l.id !== id || (copy.data && l.version > copy.version!) ? [l] : copy.data ? [{ id, version: copy.version!, seq: copy.seq! }] : []));
}

/** When it happens, 0 while it does. */
const timers = new Map<string, { at: number; timer: number }>();
function later(id: string, ms: number) {
  const at = Date.now() + ms;
  const before = timers.get(id);
  if (before && before.at <= at) return;
  clearTimeout(before?.timer);
  const timer = window.setTimeout(async () => {
    // The device that has changed the note usually sends the copy together with it.
    if (!(await stale(id))) return void timers.delete(id);
    timers.set(id, { at: 0, timer });
    const failed = await bring(id).then(() => 0, (e) => (e instanceof ApiError && e.status) || 1);
    timers.delete(id);
    if (!failed) void check(); // there may be more by now
    // Too large stays too large until the next change. The note may also be one that this device hasn't loaded yet.
    else if (failed !== 413 && store.lists.some((l) => l.id === id)) later(id, 30_000);
  }, ms);
  timers.set(id, { at, timer });
}

/** Which of the two is newer, null when they are the same. A text that is too long keeps the last copy that wasn't. */
async function stale(id: string) {
  const copy = store.lists.find((l) => l.id === id);
  if (!copy) return null;
  if (!copy.seq) return "note";
  const note = await saved(id);
  return note && note.seq! > copy.seq && fitsLink(note.body) ? "copy" : null;
}

/**
 * After every change from the server. What strangers have changed comes in at once, and first on a device that somebody
 * looks at. When the note has changed, the device that did it is faster, and the others only do it if it couldn't.
 */
async function check(own?: string) {
  for (const { id } of store.lists) {
    const old = await stale(id);
    if (old === "note") later(id, 1 + Math.random() * 300 + (document.hidden ? 3000 : 0));
    else if (old) later(id, own === id ? 1 : 3000 + Math.random() * 3000);
  }
}
setListHandler(check);
