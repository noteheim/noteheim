import { key as account } from "./account";
import { api, ApiError } from "./api";
import { shareKey } from "./crypto";
import { valid, type NewPoll } from "./poll";
import { Poll, type View } from "./polls.svelte";
import { store } from "./store.svelte";
import { setPollHandler } from "./sync";

/** For the devices of the account. The server gets the poll when it's needed there the first time. */
export class OwnPoll extends Poll {
  constructor(private id: string, private note: NewPoll) {
    super(shareKey(account, id));
    const { question, options, names, multiple, adding, revote, shuffle, right, until } = note;
    this.state = {
      question, names, multiple, adding, revote, shuffle, right, until, options: options.map((text, id) => ({ id, text })),
      over: !!until && until <= Date.now(), version: 0, removed: 0, votes: 0, results: true, since: 0, ballots: new Map(), mine: null,
    };
    if (until) this.expire(until);
  }
  /** A poll that the server doesn't know ends here. */
  private expire(until: number) {
    if (this.state.version || this.state.over) return;
    if (until <= Date.now()) this.state = { ...this.state, over: true };
    else setTimeout(() => this.expire(until), Math.min(until - Date.now(), 2 ** 31 - 1));
  }
  private request(method: string, path = "", body?: object) {
    return api<{ poll: View | null }>(method, `/api/messages/${this.id}/poll${path}`, body);
  }
  private connection = 0;
  /** It's on the screen. After that the server says what has changed, for as long as the connection lasts. */
  seen() {
    if (this.connection === store.connection) return;
    this.connection = store.connection;
    this.reload();
  }
  async start() {
    if (this.state.version) return;
    const { question, options, names, multiple, adding, revote, shuffle, right, until } = this.note;
    const { notes } = this;
    this.take((await this.request("PUT", "", {
      data: notes.seal("poll", { question, multiple, shuffle }), names, adding, revote, until,
      options: options.map((o) => notes.seal("option", o)), ...(right !== null && { answer: notes.seal("answer", right) }),
    })).poll);
  }
  protected async call(what: "load" | "vote" | "add", body?: object) {
    if (what === "load") return this.request("GET", `?since=${this.since}`);
    await this.start();
    return what === "vote" ? this.request("PUT", "/vote", body) : this.request("POST", "/options", body);
  }
  async remove(option: number) {
    await this.start();
    for (;;) {
      const { version, ballots, options, multiple } = this.state;
      const left = options.map((o) => o.id).filter((o) => o !== option);
      // Whoever voted only for this one can vote again.
      const empty = [...ballots].filter(([, b]) => Array.isArray(b.choices) && b.choices.includes(option) && !valid(b.choices, left, multiple).length);
      try {
        return this.take((await this.request("DELETE", `/options/${option}`, { version, ballots: empty.map(([id]) => id), since: version })).poll);
      } catch (e) {
        if (!(e instanceof ApiError && e.status === 409)) throw e;
        this.take((e.extra as unknown as { poll: View }).poll); // somebody has voted in the meantime
      }
    }
  }
}

const own = new Map<string, OwnPoll>();
export function ownPoll(id: string, note: NewPoll) {
  if (!own.has(id)) own.set(id, new OwnPoll(id, note));
  return own.get(id)!;
}
setPollHandler((polls) => polls.forEach((p) => own.get(p.id)?.got(p)));
