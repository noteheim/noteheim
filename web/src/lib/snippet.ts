/**
 * A snippet is a longer text in Markdown with a title. It's a note that starts with "# Title" and an empty line, or with
 * "#" alone when it has no title. Apps from before show it as such text and can edit it.
 * Snippet.kt in the Android app has the same rules.
 */
export interface Snippet {
  title: string;
  text: string;
}

const SNIPPET = /^#(?: (.*?))?\r?\n\r?\n([\s\S]*)$/;

export const isSnippet = (body: string) => SNIPPET.test(body);
export function parseSnippet(body: string): Snippet | null {
  const [all, title, text] = SNIPPET.exec(body) ?? [];
  return all === undefined ? null : { title: (title ?? "").trim(), text };
}
export const formatSnippet = ({ title, text }: Snippet) => `#${title.trim() && ` ${title.trim().replace(/\s+/g, " ")}`}\n\n${text}`;

/** Without the most common marks, for places with a single line. */
export const unmarked = (text: string) =>
  text
    .replace(/!?\[([^[\]\n]*)\]\([^()\s]*\)/g, "$1")
    .replace(/\*\*|~~|`+|^[ \t]*(?:#{1,6} |> |[-*+] (?:\[[ xX]\] )?)|(?<!\w)[*_](?=\S)|(?<=\S)[*_](?!\w)/gm, "");

/** Long enough that a page of its own is nicer than a few lines in the chat. */
export const isLong = (body: string) => body.length > 280 || body.split("\n", 4).length > 3;

/** A title from a text without one, if its first line looks like that. */
export function toSnippet(body: string): Snippet {
  const known = parseSnippet(body);
  if (known) return known;
  const [, mark, line, rest] = /^\s*(#{1,6} )?(\S.{0,79})(?:\r?\n(?:[ \t]*\r?\n)*|$)([\s\S]*)$/.exec(body) ?? [];
  // A heading, or a line with an empty one under it.
  const title = line && (mark || (/^\S.*\r?\n[ \t]*\r?\n/.test(body.trimStart()) && !/^([-*+>|]|\d+[.)]|```)/.test(line)));
  return title ? { title: line.trim(), text: rest } : { title: "", text: body };
}

/** The name of the file it's saved to. */
export const fileName = (title: string) => `${title.replace(/[\\/:*?"<>|\p{Cc}]+/gu, " ").replace(/\s+/g, " ").trim().slice(0, 80) || "Snippet"}.md`;

/** What is as long as this fits into a copy behind a public link, encrypted and in JSON. See COPY in the cloud's limits.ts. */
export const fitsLink = (body: string) => body.length < 100_000 || new Blob([JSON.stringify(body)]).size < 390_000;

/** The text after a tick, whose letter between the brackets is at `at`. */
export const toggle = (text: string, at: number) => text.slice(0, at) + (text[at] === " " ? "x" : " ") + text.slice(at + 1);

/* ---------- Several devices at once ---------- */

/** After so many changed lines at once, everything between them counts as changed. The memory grows with its square. */
const CHANGES = 1500;

/** Where each line of `a` is in `b`, -1 when it isn't there anymore. The fewest changes that make one of the other (Myers). */
export function follow(a: string[], b: string[]): number[] {
  const to = new Array<number>(a.length).fill(-1);
  let [start, end] = [0, 0];
  const short = Math.min(a.length, b.length);
  while (start < short && a[start] === b[start]) to[start] = start++;
  while (end < short - start && a[a.length - 1 - end] === b[b.length - 1 - end]) end++, (to[a.length - end] = b.length - end);
  const [n, m] = [a.length - start - end, b.length - start - end];
  if (!n || !m) return to;
  const max = Math.min(n + m, CHANGES);
  /** How far in `a` it gets on each diagonal. Each step is kept, so that the way can be followed back. */
  const steps: Int32Array[] = [];
  let far = new Int32Array(2 * max + 3);
  for (let d = 0; d <= max; d++) {
    steps.push(far.slice(max - d, max + d + 3));
    for (let k = -d; k <= d; k += 2) {
      let x = k === -d || (k !== d && far[max + k] < far[max + k + 2]) ? far[max + k + 2] : far[max + k] + 1;
      while (x < n && x - k < m && a[start + x] === b[start + x - k]) x++;
      far[max + 1 + k] = x;
      if (x < n || x - k < m) continue;
      let y = m;
      for (x = n; d >= 0; d--) {
        const was = steps[d]; // the diagonal k is at k + d + 1 in it
        const k = x - y;
        const from = k === -d || (k !== d && was[k + d] < was[k + d + 2]) ? k + 1 : k - 1;
        const [px, py] = d ? [was[from + d + 1], was[from + d + 1] - from] : [0, 0];
        while (x > px && y > py) to[start + --x] = start + --y;
        [x, y] = [px, py];
      }
      return to;
    }
  }
  return to;
}

/** All lines of both in their order, and what they share only once. */
function both(mine: string[], theirs: string[]) {
  const result: string[] = [];
  let [m, t] = [0, 0];
  const to = follow(mine, theirs);
  for (let i = 0; i <= mine.length; i++) {
    if (to[i] < 0) continue;
    const end = to[i] ?? theirs.length;
    result.push(...theirs.slice(t, end), ...mine.slice(m, i + 1));
    [m, t] = [i + 1, end + 1];
  }
  return result;
}

const same = (a: string[], b: string[]) => a.length === b.length && a.every((x, i) => x === b[i]);
/** One place that at least one side has changed. */
function settle(base: string[], mine: string[], theirs: string[]): string[] {
  if (same(mine, base) || same(mine, theirs)) return theirs;
  if (same(theirs, base)) return mine;
  // Two ticks right under each other.
  if (mine.length === base.length && theirs.length === base.length) {
    const lines = base.map((b, i) => (mine[i] === b ? theirs[i] : theirs[i] === b || theirs[i] === mine[i] ? mine[i] : null));
    if (lines.every((l) => l !== null)) return lines;
  }
  return both(mine, theirs);
}

/** Brings together what two sides have made of the same text, by lines. Where both have changed the same place, both stay. */
export function mergeText(base: string, mine: string, theirs: string) {
  if (theirs === base || mine === theirs) return mine;
  if (mine === base) return theirs;
  const [b, m, t] = [base, mine, theirs].map((s) => s.split("\n"));
  const [toMine, toTheirs] = [follow(b, m), follow(b, t)];
  const result: string[] = [];
  let at = { b: 0, m: 0, t: 0 };
  for (let i = 0; i <= b.length; i++) {
    if (i < b.length && (toMine[i] < 0 || toTheirs[i] < 0)) continue;
    const [endMine, endTheirs] = i < b.length ? [toMine[i], toTheirs[i]] : [m.length, t.length];
    for (const l of settle(b.slice(at.b, i), m.slice(at.m, endMine), t.slice(at.t, endTheirs))) result.push(l);
    if (i < b.length) result.push(b[i]);
    at = { b: i + 1, m: endMine + 1, t: endTheirs + 1 };
  }
  return result.join("\n");
}

/** The same for whole notes, of which at least one is a snippet. Of two new titles `mine` wins. */
export function mergeSnippet(base: string, mine: string, theirs: string) {
  const [b, m, t] = [base, mine, theirs].map((s) => parseSnippet(s) ?? { title: "", text: s });
  return formatSnippet({ title: m.title === b.title ? t.title : m.title, text: mergeText(b.text, m.text, t.text) });
}
