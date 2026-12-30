import { isSnippet, mergeSnippet } from "./snippet";

/**
 * A checklist is a note with a line for every item, "- [ ] milk" or "- [x] bread", and an optional title above them.
 * Apps from before show it as such text, can edit it and keep all of it. They would lose anything stored next to the text.
 * List.kt in the Android app has the same rules.
 */
export interface Row {
  text: string;
  /** Null for a line that isn't an item. An older app may have added it. */
  done: boolean | null;
}
export interface List {
  title: string;
  rows: Row[];
}

/** A text from somewhere else can have line breaks of another kind in it, which "." doesn't match. */
const ITEM = /^\s*[-*] \[([ xX])\](?:\s+([^]*))?$/;

/** Any text, line by line. */
export function lines(body: string): List {
  const rows: Row[] = [];
  for (const line of body.split(/\r?\n/)) {
    const [item, tick, text] = ITEM.exec(line) ?? [];
    rows.push(item === undefined ? { text: line.trim(), done: null } : { text: (text ?? "").trim(), done: tick !== " " });
  }
  return { title: rows[0].done === null ? rows.shift()!.text : "", rows: rows.filter((r) => r.text || r.done !== null) };
}

/** Null when the text is something else, which may still have a few items in it. */
export function parseList(body: string): List | null {
  if (!body.includes("[") || isSnippet(body)) return null; // most notes
  const list = lines(body);
  const items = list.rows.filter((r) => r.done !== null).length;
  return items && items * 2 >= list.rows.length ? list : null;
}

export const formatList = ({ title, rows }: List) =>
  [...(title ? [title] : []), ...rows.map((r) => (r.done === null ? r.text : `- [${r.done ? "x" : " "}] ${r.text}`))].join("\n");

/** What is worth keeping of what somebody has typed. Without an item it wouldn't be a checklist anymore. */
export function tidy({ title, rows }: List): List {
  const kept = rows.map((r) => ({ text: r.text.trim(), done: r.done })).filter((r) => r.text);
  return { title: title.trim(), rows: kept.length ? kept : [{ text: "", done: false }] };
}

/** Without the marks, for the search and for reminders. */
export const plain = ({ title, rows }: List) => [title, ...rows.map((r) => r.text)].filter(Boolean).join("\n");

/* ---------- Several people at once ---------- */

/** "milk" and "oat milk" are the same item, "milk" and "bread" aren't. */
function similar(a: string, b: string) {
  const short = Math.min(a.length, b.length);
  let [start, end] = [0, 0];
  while (start < short && a[start] === b[start]) start++;
  while (end < short - start && a.at(-1 - end) === b.at(-1 - end)) end++;
  return (start + end) * 2 >= short;
}

/** Which row of `now` each row of `before` has become, -1 for a deleted one. */
function follow(before: Row[], now: Row[]) {
  const places = new Map<string, number[]>();
  now.forEach((r, i) => places.set(r.text, [...(places.get(r.text) ?? []), i]));
  const to = before.map((r) => places.get(r.text)?.shift() ?? -1);
  const taken = new Set(to);
  // Edited: another text in the same place.
  let last = -1;
  before.forEach((r, i) => {
    const next = last + 1;
    if (to[i] < 0 && next < now.length && !taken.has(next) && similar(r.text, now[next].text)) taken.add((to[i] = next));
    if (to[i] >= 0) last = to[i];
  });
  return to;
}

/**
 * Brings together what two sides have made of the same rows. Everything is decided for each item by itself: a tick here
 * doesn't touch a new text there. What both sides have added stays once, so repeating a change does nothing.
 * Rows of `mine` keep their other fields.
 */
export function mergeRows<T extends Row>(base: Row[], mine: T[], theirs: Row[]): (T | Row)[] {
  const before = base.filter((r) => r.text);
  const other = theirs.filter((r) => r.text);
  const [toMine, toOther] = [follow(before, mine), follow(before, other)];
  /** What a row is in the end, for both of the rows it comes from. */
  const ends = { mine: new Map<number, T | Row>(), other: new Map<number, T | Row>() };
  before.forEach((b, i) => {
    const [m, o] = [mine[toMine[i]], other[toOther[i]]];
    if (m && o) {
      const row = { ...m, text: m.text === b.text ? o.text : m.text, done: m.done === b.done ? o.done : m.done };
      ends.mine.set(toMine[i], row);
      ends.other.set(toOther[i], row);
    } else if (m && m.text !== b.text) ends.mine.set(toMine[i], m); // deleted there, but changed here
    else if (o && o.text !== b.text) ends.other.set(toOther[i], o);
  });
  const known = { mine: new Set(toMine), other: new Set(toOther) };
  const fresh = new Map<string, number[]>();
  other.forEach((r, i) => known.other.has(i) || fresh.set(r.text, [...(fresh.get(r.text) ?? []), i]));
  mine.forEach((r, i) => {
    if (known.mine.has(i)) return;
    const same = fresh.get(r.text)?.shift();
    const row = same === undefined ? r : { ...r, done: r.done || other[same].done };
    ends.mine.set(i, row);
    if (same !== undefined) ends.other.set(same, row);
  });
  for (const i of [...fresh.values()].flat()) ends.other.set(i, other[i]);

  // The order is from whoever has changed it, and the rows that only the other side has go after the same row as there.
  const stayed = toMine.filter((i) => i >= 0);
  const moved = stayed.some((x, i) => i > 0 && x < stayed[i - 1]);
  const inOrder = (e: Map<number, T | Row>) => [...e].sort(([a], [b]) => a - b).map(([, row]) => row);
  const [first, second] = moved ? [inOrder(ends.mine), inOrder(ends.other)] : [inOrder(ends.other), inOrder(ends.mine)];
  const result = [...first];
  const here = new Set(first);
  let at = 0;
  for (const row of second) {
    if (here.has(row)) at = result.indexOf(row) + 1;
    else result.splice(at++, 0, row);
  }
  return result;
}

/** The same for whole notes, also for snippets. Of two new titles, or two new texts of one item, `mine` wins. */
export function merge(base: string, mine: string, theirs: string) {
  if (theirs === base || mine === theirs) return mine;
  if (mine === base) return theirs;
  if (isSnippet(mine) || isSnippet(theirs)) return mergeSnippet(base, mine, theirs);
  const [b, m, t] = [lines(base), lines(mine), lines(theirs)];
  const rows = mergeRows(b.rows, m.rows.filter((r) => r.text), t.rows);
  const title = m.title === b.title ? t.title : m.title;
  // An emptied checklist is still one.
  return formatList({ title, rows: rows.length || !parseList(theirs) ? rows : [{ text: "", done: false }] });
}

/* ---------- Typing ---------- */

/** The ticks after the text was changed: they stay with their lines, and new lines have none. */
export function retick(before: Row[], texts: string[]): Row[] {
  let [start, end] = [0, 0];
  const short = Math.min(before.length, texts.length);
  while (start < short && before[start].text === texts[start]) start++;
  while (end < short - start && before.at(-1 - end)!.text === texts.at(-1 - end)) end++;
  return texts.map((text, i) => {
    const from = i < texts.length - end ? i : before.length - (texts.length - i);
    return { text, done: !!text && (from < before.length - end || i >= texts.length - end) && !!before[from]?.done };
  });
}

/** Lines from somewhere else, without the marks that lists have there. */
export const pasted = (text: string): Row[] =>
  text.replace(/\n+$/, "").split(/\r?\n/).map((line) => {
    const [, box, tick, rest] = /^\s*(?:(?:[-*+•] )?(\[([ xX])\]|☐|☑|✓|✅)\s*|[-*+•]\s+)([^]*)$/.exec(line) ?? [];
    return { text: (rest ?? line).trim(), done: (tick ?? " ") !== " " || /[☑✓✅]/.test(box ?? "") };
  });
