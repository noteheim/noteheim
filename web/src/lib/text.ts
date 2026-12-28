export type Part = { kind: "text" | "code" | "block"; text: string } | { kind: "link"; text: string; url: string };

const TOKEN = /```(?:[\w+-]*\n)?([\s\S]+?)```|`([^`\n]+)`|((?:https?:\/\/|www\.)[^\s<>"]+)/g;

/** Splits a message into plain text, code and links. The result is rendered as elements, never as HTML. */
export function parse(body: string): Part[] {
  const parts: Part[] = [];
  let at = 0;
  const text = (to: number) => to > at && parts.push({ kind: "text", text: body.slice(at, to) });
  for (const m of body.matchAll(TOKEN)) {
    text(m.index);
    at = m.index + m[0].length;
    if (m[1] !== undefined) {
      parts.push({ kind: "block", text: m[1].replace(/\n$/, "") });
      if (body[at] === "\n") at++;
    } else if (m[2] !== undefined) parts.push({ kind: "code", text: m[2] });
    else {
      const url = trimLink(m[3]);
      at -= m[3].length - url.length;
      parts.push({ kind: "link", text: url, url: url.startsWith("www.") ? `https://${url}` : url });
    }
  }
  text(body.length);
  return parts;
}

/** "(see https://a.b/c)." links to https://a.b/c, while https://a.b/x_(y) keeps its bracket. */
function trimLink(url: string) {
  for (;;) {
    const last = url.at(-1)!;
    if (/[.,;:!?'"*]/.test(last) || (last === ")" && url.split(")").length > url.split("(").length)) url = url.slice(0, -1);
    else return url;
  }
}

/** The address, when the message is a single link and nothing else. */
export function onlyLink(body: string) {
  const url = body.trim();
  if (!/^(https?:\/\/|www\.)[^\s<>"]+$/.test(url) || trimLink(url) !== url) return null;
  return url.startsWith("www.") ? `https://${url}` : url;
}

/** "14:05". One for all the notes, because making it takes longer than using it. */
export const clock = new Intl.DateTimeFormat([], { hour: "numeric", minute: "2-digit" });
const relative = new Intl.RelativeTimeFormat("en", { numeric: "auto" });
/** "3 hours ago" */
export function ago(t: number) {
  const minutes = Math.floor((Date.now() - t) / 60_000);
  if (minutes < 1) return "just now";
  if (minutes < 60) return relative.format(-minutes, "minute");
  if (minutes < 24 * 60) return relative.format(-Math.floor(minutes / 60), "hour");
  if (minutes < 7 * 24 * 60) return relative.format(-Math.floor(minutes / 60 / 24), "day");
  return new Date(t).toLocaleDateString([], { dateStyle: "medium" });
}

/** "March 2025", "March to May 2025" or "November 2024 to May 2025" */
export function months(from: number, to: number) {
  const name = (t: number) => new Date(t).toLocaleDateString("en", { month: "long", year: "numeric" });
  const [a, b] = [name(from), name(to)];
  if (a === b) return a;
  return `${a.slice(-4) === b.slice(-4) ? a.slice(0, -5) : a} to ${b}`;
}

/** One to three emoji and nothing else are shown large. */
export function isBigEmoji(body: string) {
  const s = body.trim();
  if (!s || s.length > 40 || !/\p{Extended_Pictographic}|\p{Regional_Indicator}/u.test(s)) return false;
  if (/[^\p{Emoji}\p{Emoji_Component}\u200d\ufe0f\s]|[0-9#*]/u.test(s)) return false;
  return [...new Intl.Segmenter().segment(s.replace(/\s/g, ""))].length <= 3;
}

export const fold = (s: string) => s.normalize("NFD").replace(/\p{M}/gu, "").toLowerCase();
const WORD = /[\p{L}\p{N}\p{M}]+/gu;
const words = (s: string) => (s.match(WORD) ?? []).map(fold).filter(Boolean);

/** Every word has to be the beginning of some word in the text, without accents: "zlt ko" finds "Žltý kôň". The text has to be folded. */
export function matcher(query: string) {
  const wanted = words(query).map((w) => new RegExp(`(?:^|[^\\p{L}\\p{N}\\p{M}])${w}`, "u"));
  return (folded: string) => wanted.length > 0 && wanted.every((w) => w.test(folded));
}

/** Where the search matched, as [start, end]. The same rules as `matcher`. */
export function matches(text: string, query: string): [number, number][] {
  const terms = words(query).sort((a, b) => b.length - a.length);
  const found: [number, number][] = [];
  for (const { 0: word, index } of text.matchAll(WORD)) {
    const term = terms.find((t) => fold(word).startsWith(t));
    if (!term) continue;
    let end = word.length;
    while (fold(word.slice(0, end)).length > term.length) end--;
    found.push([index, index + end]);
  }
  return found;
}

/** Every second piece is a match. */
export function split(text: string, query: string): string[] {
  const pieces: string[] = [];
  let at = 0;
  for (const [start, end] of query ? matches(text, query) : []) {
    pieces.push(text.slice(at, start), text.slice(start, end));
    at = end;
  }
  return [...pieces, text.slice(at)];
}
