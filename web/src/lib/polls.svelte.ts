import { api, ApiError } from "./api";
import { Notes } from "./crypto";
import { NAME, oneLine, OPTION, QUESTION, valid, type NewPoll } from "./poll";

/**
 * Polls while they run. Every vote is encrypted by itself with the key in the links, and the server only decides who may
 * write one and who gets them. Everything is counted here.
 */

/** What the server says about a poll, see server/src/polls.rs. */
export interface View {
  data: string;
  names: NewPoll["names"];
  adding: boolean;
  revote: boolean;
  until: number | null;
  over: boolean;
  /** Goes up with every change. */
  version: number;
  /** The version when an option was deleted the last time. */
  removed: number;
  votes: number;
  options: { id: number; data: string }[];
  /** Whether this person sees them: after voting, after the end, or because of the link. */
  results: boolean;
  answer: string | null;
  /** `ballots` are those that have changed after this version. */
  since: number;
  ballots: { id: number; data: string; name?: string | null }[];
  /** Not in live updates. */
  mine?: { data: string; name: string | null } | null;
  /** For a visitor: whether their link is for voting. The account gets its links here, but asks for them in linked.ts. */
  write?: string | boolean | null;
}

export interface Ballot {
  choices: unknown;
  /** Still encrypted, because most names are never shown. */
  name: string | null;
}
interface State extends Omit<View, "data" | "options" | "answer" | "ballots" | "mine"> {
  question: string;
  multiple: boolean;
  shuffle: boolean;
  options: { id: number; text: string }[];
  right: number | null;
  ballots: Map<number, Ballot>;
  mine: { choices: number[]; name: string } | null;
}

export abstract class Poll {
  state = $state.raw<State>()!;
  /** The server has said something about it. */
  known = $state(false);
  /** Why it doesn't. */
  problem = $state("");
  /** Whoever votes in it. */
  readonly voter: string = "";
  protected notes: Notes;
  constructor(key: string) {
    this.notes = new Notes(key);
  }

  protected abstract call(what: "load" | "vote" | "add", body?: object): Promise<{ poll: View | null }>;

  private open(about: string, data: string | null | undefined): any {
    try {
      return data ? this.notes.open(about, data) : null;
    } catch {
      return null; // a stranger has written nonsense
    }
  }
  nameOf = (b: Ballot) => oneLine(this.open("name", b.name) || "Somebody", NAME);

  /** Throws if the key is wrong. */
  protected take(v: View | null) {
    this.known = true;
    const old = this.state;
    if (!v || (old && v.version < old.version)) return;
    const { question, multiple, shuffle } = this.notes.open("poll", v.data) as any;
    const options = v.options.map(({ id, data }) => ({ id, text: oneLine(this.open("option", data), OPTION) || "?" }));
    const ballots = new Map(v.since ? old.ballots : []);
    for (const { id, data, name } of v.ballots) ballots.set(id, { choices: this.open("vote", data), name: name ?? null });
    const mine = v.mine && { choices: valid(this.open("vote", v.mine.data), options.map((o) => o.id), multiple), name: this.open("name", v.mine.name) ?? "" };
    const right = this.open("answer", v.answer);
    this.state = { ...old, ...v, question: oneLine(question, QUESTION), multiple: !!multiple, shuffle: !!shuffle, options, ballots, right, mine: mine === undefined ? old.mine : mine };
    clearTimeout(this.ending);
    // Not all at once, and again if the clock here is ahead.
    if (v.until && !v.over) this.ending = window.setTimeout(this.reload, Math.min(Math.max(v.until - Date.now(), 0) + 500 + Math.random() * 2000, 2 ** 31 - 1));
  }
  private ending = 0;

  /** A live update. */
  got(v: View) {
    const s = this.state;
    if (v.version <= s.version) return;
    // There are only the newest votes in it, and after an option was deleted all of them are needed.
    if (v.removed !== s.removed || v.since > s.version || v.results !== s.results) this.reload();
    else this.take(v);
  }

  protected get since() {
    return this.state?.results ? this.state.version : 0;
  }
  private loading: Promise<void> | undefined;
  private again = false;
  load() {
    this.again = !!this.loading;
    return (this.loading ??= (async () => {
      try {
        do {
          this.again = false;
          this.take((await this.call("load")).poll);
        } while (this.again);
      } finally {
        this.loading = undefined;
      }
    })());
  }
  private later = 0;
  reload = () => {
    clearTimeout(this.later);
    this.load().then(() => (this.problem = ""), (e) => {
      const refused = e instanceof ApiError && e.status < 500 && e.status !== 429;
      if (refused) this.problem = e.message;
      else this.later = window.setTimeout(this.reload, 5000 + Math.random() * 5000);
    });
  };

  /** Does something that the server may refuse because of what has changed in the meantime. */
  protected async change(what: "vote" | "add", body: object) {
    try {
      const { poll } = await this.call(what, { ...body, since: this.since });
      this.take(poll);
      return poll!;
    } catch (e) {
      if (!(e instanceof ApiError)) throw e;
      if (e.status === 403) this.reload();
      if (e.status !== 409) throw e;
      this.take((e.extra as { poll: View }).poll);
      throw new ApiError(409, "An option was deleted in the meantime. Please choose again.");
    }
  }
  vote(choices: number[], name: string) {
    const { names, removed } = this.state;
    return this.change("vote", { data: this.notes.seal("vote", choices), ...(names !== "none" && { name: this.notes.seal("name", oneLine(name, NAME)) }), removed });
  }
  /** Returns its id. */
  async add(text: string) {
    // From the answer itself. By now somebody else may have added one too.
    const { options } = await this.change("add", { data: this.notes.seal("option", oneLine(text, OPTION)) });
    return Math.max(...options.map((o) => o.id));
  }
}

/** For somebody with a link. */
export class VisitedPoll extends Poll {
  /** The link was revoked. */
  gone = $state(false);
  readonly voter: string;
  private stored: string;
  name = "";
  constructor(private token: string, key: string) {
    super(key);
    this.stored = `poll ${token}`;
    const { voter, name } = JSON.parse(localStorage.getItem(this.stored) ?? "{}");
    this.name = name ?? "";
    // Whoever knows it can change the vote. It stays in this browser only if there is one.
    this.voter = voter ?? Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, "0")).join("");
  }
  first(v: View) {
    this.take(v);
    return this;
  }
  protected async call(what: "load" | "vote" | "add", body?: object) {
    try {
      const method = { load: "GET", vote: "PUT", add: "POST" }[what];
      return await api(method, `/api/shared/${this.token}?voter=${this.voter}&since=${this.since}`, body);
    } catch (e) {
      if (e instanceof ApiError && e.status === 404) this.gone = true;
      throw e;
    }
  }
  vote(choices: number[], name: string) {
    // Before the vote, because the answer can get lost.
    this.name = name;
    localStorage.setItem(this.stored, JSON.stringify({ voter: this.voter, name }));
    return super.vote(choices, name);
  }
}
