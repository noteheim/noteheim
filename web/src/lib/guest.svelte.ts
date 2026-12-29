import { api, ApiError } from "./api";
import { Notes } from "./crypto";
import { merge } from "./list";
import { isSnippet } from "./snippet";

/** What is in the copy. `note` is what the note said when they were last the same, so that changes can be merged. */
export interface Content {
  body: string;
  note: string;
}

export const lock = (key: string) => {
  const notes = new Notes(key);
  return {
    /** A snippet can be long, so it's there once when both are the same. The apps before snippets need both in a checklist. */
    seal: ({ body, note }: Content) => notes.seal("list", body === note && isSnippet(body) ? { body } : { body, note }),
    /** Throws when the key is wrong. */
    open(data: string): Content {
      const { body, note = body } = notes.open("list", data);
      if (typeof body !== "string" || typeof note !== "string") throw new Error("not a text");
      return { body, note };
    },
  };
};

/** What the server says about a public link to a checklist or a snippet. */
export interface Shared {
  data: string;
  version: number;
  /** Whoever has the link can change it. */
  write: boolean;
}

/** A checklist or a snippet behind a public link, for somebody without an account. Their changes are merged with everybody else's. */
export class Guest {
  private copy = $state.raw<Content & Shared>()!;
  /** Not saved yet. */
  private mine = $state.raw<{ base: string; body: string } | null>(null);
  problem = $state("");
  over = $state(false);
  body = $derived.by(() => (this.mine ? merge(this.mine.base, this.mine.body, this.copy.body) : this.copy.body));
  write = $derived.by(() => this.copy.write && !this.over);
  waiting = $derived.by(() => !!this.mine);

  private sending = false;
  private timer = 0;
  private lock;
  constructor(private token: string, key: string, first: Shared) {
    this.lock = lock(key);
    this.copy = { ...this.lock.open(first.data), ...first };
    addEventListener("online", () => this.send());
  }

  got(s: Shared) {
    if (s.version < this.copy.version || (s.version === this.copy.version && s.write === this.copy.write)) return;
    try {
      this.copy = { ...this.lock.open(s.data), ...s };
    } catch {
      // Somebody has written nonsense there. A device of the account replaces it.
      this.copy = { ...this.copy, version: s.version, write: s.write };
    }
  }

  save(base: string, body: string) {
    // From the copy as it is now, so that an item of somebody else in it can be deleted as well.
    this.mine = { base: this.copy.body, body: merge(base, body, this.body) };
    void this.send();
  }

  private async send() {
    clearTimeout(this.timer);
    if (this.sending || !this.write) return;
    this.sending = true;
    while (this.mine && this.write) {
      const { mine, copy, body } = this;
      try {
        if (body !== copy.body) this.got(await api<Shared>("PUT", `/api/shared/${this.token}`, { data: this.lock.seal({ body, note: copy.note }), version: copy.version }));
        // More may have been written in the meantime.
        if (this.mine === mine) this.mine = null;
        else if (this.mine.base === copy.body) this.mine = { base: body, body: this.mine.body };
        this.problem = "";
      } catch (e) {
        const status = e instanceof ApiError ? e.status : 0;
        if (status === 409) {
          this.got((e as ApiError).extra as Shared);
          continue;
        }
        if (status === 404) this.over = true;
        else if (status === 403) this.copy = { ...this.copy, write: false };
        else {
          this.problem = status === 413 || status === 429 ? (e as ApiError).message : "The server can't be reached.";
          if (status !== 413) this.timer = window.setTimeout(() => this.send(), status === 429 ? 20_000 : 3000);
        }
        break;
      }
    }
    this.sending = false;
  }
}
