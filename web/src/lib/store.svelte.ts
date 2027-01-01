import * as db from "./db";
import { written } from "./geo";
import type { Me, Message, Op } from "./types";

const PAGE = 100;

/** Both lists as one, oldest first, with the newer version of what is in both. */
function newer(a: Message[], b: Message[]) {
  const byId = new Map(a.map((m) => [m.id, m]));
  for (const m of b) if (!((byId.get(m.id)?.seq ?? -1) > m.seq!)) byId.set(m.id, m);
  return [...byId.values()].sort((a, b) => a.created_at - b.created_at);
}

/** What the screen shows. `messages` is a window over the local database that grows as you scroll up. */
class Store {
  me = $state.raw<Me | null>(null);
  messages = $state.raw<Message[]>([]);
  outbox = $state.raw<Op[]>([]);
  /** Fraction uploaded, by file id. */
  progress = $state<Record<string, number>>({});
  /** The file that is being compressed, and `progress` says how far it is. */
  compressing = $state("");
  online = $state(false);
  /** Goes up with every new one. What the server doesn't repeat has to be loaded again then. */
  connection = $state(0);
  /** Files the cloud has deleted to make space. Their notes are still here. */
  removed = $state.raw<ReadonlySet<string>>(new Set());
  /** Checklists and snippets with a public link, and which version of the note its copy says. 0 after somebody has changed the copy. */
  lists = $state.raw<{ id: string; version: number; seq: number }[]>([]);
  /** The server wakes up this browser for reminders. */
  push = $state(false);
  /** All of the account's history is on this device. */
  complete = $state(false);
  /** The oldest local message is in the window. */
  atStart = $state(false);

  /** There is no server (yet). */
  get local() {
    return this.me?.id === 0;
  }

  private ops = $derived.by(() => {
    const map = new Map<string, Op[]>();
    for (const o of this.outbox) {
      const ops = map.get(o.id);
      if (ops) ops.push(o);
      else map.set(o.id, [o]);
    }
    return map;
  });

  /** Everything in the archive, while it's open. */
  archive = $state.raw<Message[] | null>(null);

  /** Server state with this device's unsent changes on top, so the UI never waits for the network. Also what was archived. */
  notes = $derived(this.overlay(this.archive ? newer(this.archive, this.messages) : this.messages));
  /** What the screen shows: the chat or the archive. */
  visible = $derived(this.notes.filter((m) => !m.archived_at === !this.archive));

  overlay(messages: Message[]) {
    const known = new Set<string>();
    const list: Message[] = [];
    for (const m of messages) {
      known.add(m.id);
      const ops = this.ops.get(m.id);
      if (!ops) list.push(m);
      else if (!ops.some((o) => o.kind === "delete")) {
        const body = ops.reduce(written, m.body);
        const edit = ops.findLast((o) => o.kind === "edit" && !o.quiet);
        const remind = ops.findLast((o) => o.kind === "remind");
        const pin = ops.findLast((o) => o.kind === "pin");
        const archive = ops.findLast((o) => o.kind === "archive");
        list.push({ ...m, ...(body !== m.body && { body, preview: null }), ...(edit && { edited_at: edit.created_at }), ...(remind && { remind_at: remind.remind_at }), ...(pin && { pinned_at: pin.pinned_at }), ...(archive && { archived_at: archive.archived_at }) });
      }
    }
    for (const o of this.outbox) {
      if (o.kind !== "create" || known.has(o.id)) continue;
      const ops = this.ops.get(o.id)!;
      const body = ops.reduce(written, o.body);
      const remind_at = ops.findLast((x) => x.kind === "remind")?.remind_at;
      const pinned_at = ops.findLast((x) => x.kind === "pin")?.pinned_at;
      const archived_at = ops.findLast((x) => x.kind === "archive")?.archived_at;
      list.push({ id: o.id, body, created_at: o.created_at, files: o.files, remind_at, pinned_at, archived_at });
    }
    // Everything else in the outbox is newer than what the server has.
    return this.outbox.some((o) => o.moved) ? list.sort((a, b) => a.created_at - b.created_at) : list;
  }

  /** Notes that are or were pinned or soon will be, also those that aren't in the window. */
  private pins = $state.raw<ReadonlyMap<string, Message>>(new Map());
  track(messages: Message[]) {
    const pins = new Map(this.pins);
    for (const m of messages) {
      const have = pins.get(m.id);
      if (have ? have.seq! < m.seq! : m.pinned_at || this.ops.get(m.id)?.some((o) => o.kind === "pin")) pins.set(m.id, m);
    }
    this.pins = pins;
  }
  /** What is pinned in the chat, the last one first. Nothing while the archive is open. */
  pinned = $derived(this.archive ? [] : this.overlay([...this.pins.values()].filter((m) => !m.deleted && !this.gone.has(m.id))).filter((m) => m.pinned_at && !m.archived_at).sort((a, b) => b.pinned_at! - a.pinned_at!));

  /** The whole database, while somebody searches. Reading 100,000 notes takes seconds, too long for every letter. */
  private kept?: Promise<Message[] | undefined>;
  forgetAll() {
    this.kept = undefined;
  }

  /** Deleted since the app was opened, for a search that found them before that. */
  gone = $state.raw<ReadonlySet<string>>(new Set());

  /** Every note on this device, oldest first, also the ones that aren't in the window. */
  async all(keep = false) {
    const read = this.kept ?? db.allMessages();
    if (keep && this.complete) this.kept = read;
    const byId = new Map(((await read) ?? []).map((m) => [m.id, m]));
    for (const m of this.messages) byId.set(m.id, m);
    return this.overlay([...byId.values()].filter((m) => !m.deleted)).sort((a, b) => a.created_at - b.created_at);
  }

  pending(id: string): Op | undefined {
    return this.ops.get(id)?.[0];
  }
  /** A change of its reminder is still in the outbox. */
  reminding(id: string) {
    return !!this.ops.get(id)?.some((o) => o.kind === "remind");
  }
  /** It's still in the outbox. */
  waits(op: Op) {
    return !!this.ops.get(op.id)?.includes(op);
  }
  /** The server has refused it, so what comes after it has to wait. */
  stuck(id: string) {
    return !!this.ops.get(id)?.some((o) => o.error);
  }

  /** Reads the snapshot synchronously, so the first frame already shows the latest messages. */
  boot() {
    try {
      const snap = JSON.parse(localStorage.getItem("snapshot") ?? "null");
      if (snap) ({ me: this.me, messages: this.messages, outbox: this.outbox } = snap);
    } catch {
      localStorage.removeItem("snapshot");
    }
  }

  async load() {
    const [messages, ops, complete, removed, pins] = await Promise.all([
      db.messagesBefore(Infinity, PAGE),
      db.allOps(),
      db.getMeta<boolean>("complete"),
      db.getMeta<string[]>("removed"),
      db.withPin(),
    ]);
    this.removed = new Set([...(removed ?? []), ...this.removed]);
    // Anything typed while the database was opening is already in memory. Keep it.
    const stored = new Set(ops.map((o) => o.n));
    this.outbox = [...ops, ...this.outbox.filter((o) => !stored.has(o.n) && o.n > (ops.at(-1)?.n ?? 0) && this.fresh.has(o.n))];
    if (messages.length) this.messages = messages;
    this.pins = new Map();
    this.track(pins);
    // Those whose pin is still in the outbox.
    for (const o of this.outbox) if (o.kind === "pin") void db.getMessage(o.id).then((m) => m && this.track([m]));
    this.complete = complete ?? false;
    this.atStart = messages.length < PAGE;
  }
  /** Ops added since the page opened. */
  fresh = new Set<number>();

  async loadOlder(until?: number) {
    const oldest = this.messages[0];
    if (!oldest || this.atStart) return;
    const older = await db.messagesBefore(oldest.created_at, PAGE, until);
    if (this.messages[0] !== oldest) return;
    this.messages = [...older, ...this.messages];
    if (older.length < PAGE) this.atStart = true;
  }

  async openArchive() {
    // One that was just archived isn't marked in the database yet.
    const waiting = this.outbox.filter((o) => o.kind === "archive").map((o) => db.getMessage(o.id));
    const notes = [...(await db.archived()), ...(await Promise.all(waiting)).filter((m) => !!m)];
    this.archive = newer([], notes.filter((m) => !m.deleted));
  }

  /** The browser refuses storage, so this is the only place where the notes are. */
  volatile = false;
  /** Back to the latest messages, after somebody has looked at very old ones. */
  forgetOlder() {
    if (this.messages.length <= 10 * PAGE || this.volatile) return;
    this.messages = this.messages.slice(-PAGE);
    this.atStart = false;
  }

  /** Applies what the server sent. `keep` also keeps what is older than the window, when it couldn't be stored. */
  merge(incoming: Message[], keep = false) {
    if (!incoming.length) return;
    this.forgetAll();
    this.track(incoming);
    const gone = incoming.filter((m) => m.deleted);
    if (gone.length) this.gone = new Set([...this.gone, ...gone.map((m) => m.id)]);
    const byId = new Map(this.messages.map((m) => [m.id, m]));
    const oldest = this.atStart ? -Infinity : (this.messages[0]?.created_at ?? -Infinity);
    for (const m of incoming) {
      const have = byId.get(m.id);
      if (have && have.seq! >= m.seq!) continue;
      if (m.deleted) byId.delete(m.id);
      else if (have || keep || m.created_at > oldest) byId.set(m.id, m);
      // Older than the window: it is in the database and shows up when scrolled to.
    }
    this.messages = [...byId.values()].sort((a, b) => a.created_at - b.created_at);
    if (this.archive) {
      const archive = new Set(this.archive.map((m) => m.id));
      this.archive = newer(this.archive, incoming.filter((m) => m.archived_at || archive.has(m.id))).filter((m) => !m.deleted);
    }
    this.snapshot();
  }

  /** Deleted, before the server or the database says it. */
  hide(id: string) {
    this.forgetAll();
    this.gone = new Set([...this.gone, id]);
    this.messages = this.messages.filter((m) => m.id !== id);
    this.archive &&= this.archive.filter((m) => m.id !== id);
  }

  markRemoved(files: string[]) {
    this.removed = new Set([...this.removed, ...files]);
    void db.setMeta("removed", [...this.removed]);
  }

  private timer = 0;
  snapshot() {
    clearTimeout(this.timer);
    this.timer = window.setTimeout(() => this.writeSnapshot(), 200);
  }
  writeSnapshot() {
    if (!this.me) return;
    const messages: Message[] = [];
    let size = 0;
    for (const m of this.messages.slice(-40).reverse()) {
      size += m.body.length;
      if (size > 200_000) break;
      messages.unshift(m);
    }
    try {
      localStorage.setItem("snapshot", JSON.stringify({ me: this.me, messages, outbox: this.outbox.slice(-500) })); // load() gets all of it
    } catch {
      // Storage full: the next start reads IndexedDB instead. It still has to know whose notes these are.
      localStorage.setItem("snapshot", JSON.stringify({ me: this.me, messages: [], outbox: [] }));
    }
  }

  reset() {
    this.forgetAll();
    this.messages = [];
    this.archive = null;
    this.complete = this.atStart = false;
    this.removed = this.gone = new Set();
    this.pins = new Map();
    this.lists = [];
    localStorage.removeItem("snapshot");
  }
}

export const store = new Store();
