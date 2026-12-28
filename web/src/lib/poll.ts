import { sha256 } from "@noble/hashes/sha2.js";
import { bytesToHex, utf8ToBytes } from "@noble/hashes/utils.js";

/**
 * A poll is a note that older apps can still read: the question, a line for each option and the settings. It never
 * changes. Votes, new options and deleted ones are only on the server, see polls.svelte.ts.
 *
 *   Where to eat?
 *   ○ Pizza
 *   ○ Sushi
 *   #poll names=all revote until=1767117600000
 */
export interface NewPoll {
  question: string;
  options: string[];
  /** Who sees who voted. With "none" nobody is asked for a name. */
  names: "all" | "owner" | "none";
  multiple: boolean;
  adding: boolean;
  revote: boolean;
  shuffle: boolean;
  /** The correct option, counted from 0. */
  right: number | null;
  /** The end, in ms. */
  until: number | null;
}

export const QUESTION = 300;
export const OPTION = 100;
export const NAME = 40;
export const NEW_OPTIONS = 12;
export const OPTIONS = 30;

const SETTINGS = /^#poll names=(all|owner|none)( multiple)?( add)?( revote)?( shuffle)?(?: right=(\d{1,2}))?(?: until=(\d{13}))?$/;

export function parsePoll(body: string): NewPoll | null {
  const [question, ...options] = body.split("\n");
  const [, names, multiple, adding, revote, shuffle, right, until] = SETTINGS.exec(options.pop() ?? "") ?? [];
  if (!names || !question || !options.length || !options.every((o) => /^○ ./.test(o)) || +(right ?? 0) >= options.length) return null;
  return {
    question, options: options.map((o) => o.slice(2)), names: names as NewPoll["names"],
    multiple: !!multiple, adding: !!adding, revote: !!revote, shuffle: !!shuffle, right: right ? +right : null, until: until ? +until : null,
  };
}

/** On one line, also when somebody else has written it. */
export const oneLine = (s: unknown, max: number) => [...String(s ?? "").replace(/\s+/g, " ").trim()].slice(0, max).join("");

export const formatPoll = (p: NewPoll) => [
  oneLine(p.question, QUESTION),
  ...p.options.map((o) => `○ ${oneLine(o, OPTION)}`),
  `#poll names=${p.names}${p.multiple ? " multiple" : ""}${p.adding ? " add" : ""}${p.revote ? " revote" : ""}${p.shuffle ? " shuffle" : ""}${p.right === null ? "" : ` right=${p.right}`}${p.until ? ` until=${p.until}` : ""}`,
].join("\n");

/**
 * The part of a vote that counts. Strangers write votes, so there can be anything in them, and options that were deleted
 * since then.
 */
export function valid(choices: unknown, options: number[], multiple: boolean): number[] {
  if (!Array.isArray(choices)) return [];
  const known = [...new Set(choices)].filter((c) => options.includes(c));
  return multiple ? known : known.slice(0, 1);
}

/** Who voted for each option, and how many have voted for any. */
export function tally<B extends { choices: unknown }>(options: number[], ballots: Iterable<B>, multiple: boolean) {
  const by = new Map(options.map((o) => [o, [] as B[]]));
  let voters = 0;
  for (const b of ballots) {
    const choices = valid(b.choices, options, multiple);
    if (choices.length) voters++;
    for (const c of choices) by.get(c)!.push(b);
  }
  return { by, voters };
}

/** Another order for each voter, and always the same one for them. */
export function shuffled<O extends { id: number }>(options: O[], voter: string): O[] {
  const place = new Map(options.map((o) => [o, bytesToHex(sha256(utf8ToBytes(`${o.id} ${voter}`)))]));
  return [...options].sort((a, b) => (place.get(a)! < place.get(b)! ? -1 : 1));
}
