export type Part = { kind: "text" | "code" | "block"; text: string } | { kind: "link"; text: string; url: string };

/** After "https://" there has to be something, and not only the end of the sentence. */
const TOKEN = /```(?:[\w+-]*\n)?([\s\S]+?)```|`([^`\n]+)`|((?:https?:\/\/(?![.,;:!?'"*…“”„‘’‚«»‹›)\]])|(?<![\p{L}\p{N}_])www\.(?=[\p{L}\p{N}]))[^\s<>"]+)/giu;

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
      parts.push({ kind: "link", text: url, url: href(url) });
    }
  }
  text(body.length);
  return parts;
}

/** A keyboard may have started it with a capital letter. */
const href = (url: string) => (/^www\./i.test(url) ? `https://${url}` : url.replace(/^https?/i, (s) => s.toLowerCase()));

/** Closing quotes of every language, also those that open in another one. */
const AFTER = /[.,;:!?'"*…“”„‘’‚«»‹›]/;
/** "(see https://a.b/c)." links to https://a.b/c, while https://a.b/x_(y) keeps its bracket. */
export function trimLink(url: string) {
  for (;;) {
    const last = url.at(-1)!;
    const open = { ")": "(", "]": "[" }[last];
    if (AFTER.test(last) || (open && url.split(last).length > url.split(open).length)) url = url.slice(0, -1);
    else return url;
  }
}

/** The address, when the message is a single link and nothing else. */
export function onlyLink(body: string) {
  const url = body.trim();
  if (!/^(https?:\/\/(?![.,;:!?'"*…“”„‘’‚«»‹›)\]])|www\.(?=[\p{L}\p{N}]))[^\s<>"]+$/iu.test(url) || trimLink(url) !== url) return null;
  return href(url);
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

/** Letters with a stroke have no accent that could be taken away. */
const PLAIN: Record<string, string> = { đ: "d", ħ: "h", ı: "i", ł: "l", ø: "o", ŧ: "t" };
export const fold = (s: string) => s.normalize("NFD").replace(/\p{M}/gu, "").toLowerCase().replace(/[đħıłøŧ]/g, (c) => PLAIN[c]);
/** Written without spaces, so a word can begin anywhere. */
const DENSE = "\\p{sc=Han}\\p{sc=Hiragana}\\p{sc=Katakana}\\p{sc=Thai}\\p{sc=Lao}\\p{sc=Khmer}\\p{sc=Myanmar}";
const dense = new RegExp(`^[${DENSE}]`, "u");
const hasDense = new RegExp(`[${DENSE}]`, "u");
const EMOJI = "\\p{Extended_Pictographic}|\\p{Regional_Indicator}{2}";
const WORD = new RegExp(`[\\p{L}\\p{N}\\p{M}]+|${EMOJI}`, "gu");
const words = (s: string) => (s.match(WORD) ?? []).map(fold).filter(Boolean);
const anywhere = new RegExp(`^(?:[${DENSE}]|${EMOJI})`, "u");

/** Every word has to be the beginning of some word in the text, without accents: "zlt ko" finds "Žltý kôň". The text has to be folded. */
export function matcher(query: string) {
  const wanted = words(query).map((w) => new RegExp(anywhere.test(w) ? w : `(?:^|[^\\p{L}\\p{N}\\p{M}]|[${DENSE}])${w}`, "u"));
  return (folded: string) => wanted.length > 0 && wanted.every((w) => w.test(folded));
}

/** Where the search matched, as [start, end]. The same rules as `matcher`. */
export function matches(text: string, query: string): [number, number][] {
  const terms = words(query).sort((a, b) => b.length - a.length);
  const found: [number, number][] = [];
  if (!terms.length) return found;
  const most = terms[0].length * 4; // with accents that are characters of their own
  for (const { 0: word, index } of text.matchAll(WORD)) {
    const starts = hasDense.test(word) ? word.length : 1; // otherwise only at the beginning
    for (let at = 0; at < starts; ) {
      const rest = word.slice(at, at + most);
      const term = (!at || dense.test(rest) || dense.test(word[at - 1])) && terms.find((t) => fold(rest).startsWith(t));
      if (!term) {
        at++;
        continue;
      }
      let end = rest.length;
      while (end > 1 && fold(rest.slice(0, end)).length > term.length) end--;
      found.push([index + at, index + at + end]);
      at += end;
    }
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

/** What fits in one line, starting shortly before the match. */
export function excerpt(text: string, query: string) {
  const match = matches(text, query)[0]?.[0] ?? 0;
  const from = match - 24;
  if (from <= 0) return text.slice(0, 240);
  const space = text.indexOf(" ", from);
  return `…${text.slice(space >= 0 && space < match ? space + 1 : from, from + 240)}`; // in a long link there is none
}
