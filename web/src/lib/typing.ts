import { follow } from "./snippet";

/* What the editor of snippets does with a text. */

/** What makes `next` of a text, line by line, so that a cursor in it stays where it is. */
export function changes(text: string, next: string) {
  const [from, to] = [text.split("\n"), next.split("\n")];
  const lines = follow(from, to);
  const all: { from: number; to: number; insert: string }[] = [];
  let [a, b, start] = [0, 0, 0]; // the first lines that aren't done yet, and where the one in the old text starts
  for (let i = 0, at = 0; i <= from.length; at += (from[i++]?.length ?? 0) + 1) {
    if (i < from.length && lines[i] < 0) continue;
    const other = i < from.length ? lines[i] : to.length;
    if (i > a || other > b) {
      const end = i === from.length;
      let [was, now] = [from.slice(a, i).map((l) => `${l}\n`).join(""), to.slice(b, other).map((l) => `${l}\n`).join("")];
      let place = start;
      // The last line has no end, so the one before it gives its own.
      if (end) {
        if (was && now) [was, now] = [was.slice(0, -1), now.slice(0, -1)];
        else [was, now, place] = [was && `\n${was.slice(0, -1)}`, now && `\n${now.slice(0, -1)}`, start - 1];
      }
      let [head, tail] = [0, 0];
      const short = Math.min(was.length, now.length);
      while (head < short && was[head] === now[head]) head++;
      while (tail < short - head && was.at(-1 - tail) === now.at(-1 - tail)) tail++;
      all.push({ from: place + head, to: place + was.length - tail, insert: now.slice(head, now.length - tail) });
    }
    [a, b, start] = [i + 1, other + 1, at + (from[i]?.length ?? 0) + 1];
  }
  return all;
}

/** Instead of `from` to `to` there will be `text`, and then `start` to `end` is selected. */
export interface Change {
  from: number;
  to: number;
  text: string;
  start: number;
  end: number;
}

/** What a line starts with before its text: quotes, items, tasks and headings. */
const START = /^(?:[ \t]|> ?|[-*+] (?:\[[ xX]\] )?|\d{1,9}[.)] |#{1,6} )*/;

/** The parts of a selection that marks can go around: the text of each line, without what the line starts with. */
function texts(all: string, from: number, to: number) {
  const parts: [number, number][] = [];
  for (let at = from; at < to; at = lineEnd(all, at) + 1) {
    const [line, last] = [lineStart(all, at), lineEnd(all, at)];
    let [a, b] = [Math.max(at, line + START.exec(all.slice(line, last))![0].length), Math.min(to, last)];
    while (b > a && /\s/.test(all[b - 1])) b--;
    if (a < b) parts.push([a, b]);
  }
  return parts;
}

/** Bold, italic and code, or back without them. Without a selection it's the word at the cursor. */
export function mark(all: string, from: number, to: number, sign: string): Change {
  if (from === to) {
    while (from && /[\p{L}\p{N}\p{M}]/u.test(all[from - 1])) from--;
    while (to < all.length && /[\p{L}\p{N}\p{M}]/u.test(all[to])) to++;
  }
  while (from < to && /\s/.test(all[from])) from++;
  while (to > from && /\s/.test(all[to - 1])) to--;
  const n = sign.length;
  const parts = texts(all, from, to);
  if (parts.length === 1) [[from, to]] = parts;
  const text = all.slice(from, to);
  const has = (s: string) => s.length >= 2 * n && s.startsWith(sign) && s.endsWith(sign);
  if (parts.length > 1 && (!has(text) || text.slice(n, -n).includes(sign))) {
    const off = parts.every(([a, b]) => has(all.slice(a, b)));
    let [made, at] = ["", from];
    for (const [a, b] of parts) {
      const part = all.slice(a, b);
      made += all.slice(at, a) + (off ? part.slice(n, -n) : has(part) ? part : sign + part + sign);
      at = b;
    }
    made += all.slice(at, to);
    return { from, to, text: made, start: from, end: from + made.length };
  }
  if (all.slice(from - n, from) === sign && all.slice(to, to + n) === sign && from >= n) return { from: from - n, to: to + n, text, start: from - n, end: to - n };
  if (has(text)) return { from, to, text: text.slice(n, -n), start: from, end: to - 2 * n };
  return { from, to, text: sign + text + sign, start: from + n, end: to + n };
}

const lineStart = (all: string, at: number) => (at ? all.lastIndexOf("\n", at - 1) + 1 : 0);
const lineEnd = (all: string, at: number) => (all.indexOf("\n", at) < 0 ? all.length : all.indexOf("\n", at));

const ITEM = /^(\s*)(?:([-*+])|(\d{1,9})([.)]))( \[[ xX]\])? (.*)$/;
const PREFIX = { heading: "## ", list: "- ", task: "- [ ] ", quote: "> " };

/** The start of all selected lines, or back without it. */
export function prefix(all: string, from: number, to: number, kind: keyof typeof PREFIX): Change {
  const [start, last] = [lineStart(all, from), lineEnd(all, to)];
  const lines = all.slice(start, last).split("\n");
  const sign = PREFIX[kind];
  const wrong = kind === "heading" ? /^#{1,6} / : kind === "quote" ? /^> / : /^(?:[-*+]|\d{1,9}[.)])(?: \[[ xX]\])? /;
  const has = (l: string) => (kind === "task" ? /^\s*[-*+] \[[ xX]\] /.test(l) : kind === "list" ? /^\s*[-*+] (?!\[[ xX]\] )/.test(l) : l.trimStart().startsWith(sign));
  const filled = lines.filter((l) => l.trim());
  const off = filled.length > 0 && filled.every(has);
  const text = lines.map((l) => {
    if (!l.trim() && lines.length > 1) return l;
    const [indent] = /^\s*/.exec(l)!;
    return indent + (off ? "" : sign) + l.slice(indent.length).replace(wrong, "");
  }).join("\n");
  const at = start + text.length - (last - to);
  return { from: start, to: last, text, start: from === to ? Math.max(start, at) : start, end: from === to ? Math.max(start, at) : start + text.length };
}

/** The cells of a line in a table, from pipe to pipe. */
export function cells(line: string): { from: number; to: number }[] {
  const pipes = [...line.matchAll(/(?<!\\)\|/g)].map((m) => m.index);
  const all: { from: number; to: number }[] = [];
  let from = 0;
  for (const at of [...pipes, line.length]) {
    // Outside of the first and the last pipe there is nothing.
    if ((from && at < line.length) || line.slice(from, at).trim()) all.push({ from, to: at });
    from = at + 1;
  }
  return all;
}
const RULE = /^ {0,3}\|?[ \t]*:?-+:?[ \t]*(?:\|[ \t]*:?-+:?[ \t]*)*\|?[ \t]*$/;
export const isRule = (line: string) => line.includes("|") && RULE.test(line);

/** The table around a place: where its lines start, and which of them it is. */
export function tableAt(all: string, at: number) {
  let start = lineStart(all, at);
  if (!all.slice(start, lineEnd(all, at)).includes("|")) return null;
  const lines = [start];
  let row = 0;
  for (let up = start; up; row++) {
    up = lineStart(all, up - 1);
    if (!all.slice(up, lineEnd(all, up)).includes("|")) break;
    lines.unshift(up);
  }
  while ((start = lineEnd(all, start) + 1) <= all.length && all.slice(start, lineEnd(all, start)).includes("|")) lines.push(start);
  const line = (i: number) => all.slice(lines[i], lineEnd(all, lines[i]));
  return lines.length > 1 && isRule(line(1)) ? { lines, row, line } : null;
}
const inCell = (start: number, line: string, cell: { from: number; to: number }) => {
  const text = line.slice(cell.from, cell.to);
  const from = start + cell.from + (text.trim() ? text.length - text.trimStart().length : Math.min(1, text.length));
  return [from, from + text.trim().length];
};
const emptyRow = (columns: number) => `|${"  |".repeat(columns)}`;

/** Tab goes to the next cell and selects it. After the last one there is a new row. */
export function nextCell(all: string, from: number, back: boolean): Change | null {
  const table = tableAt(all, from);
  if (!table) return null;
  let { row } = table;
  let at = cells(table.line(row)).findIndex((c) => from <= table.lines[row] + c.to) + (back ? -1 : 1);
  if (row === 1) at = back ? -1 : Infinity;
  if (at < 0 && !row) return null;
  if (at < 0) at = cells(table.line((row -= row === 2 ? 2 : 1))).length - 1;
  else if (at >= cells(table.line(row)).length) [row, at] = [row + (row ? 1 : 2), 0];
  if (row >= table.lines.length) return newRow(all, table);
  const [start, end] = inCell(table.lines[row], table.line(row), cells(table.line(row))[at] ?? { from: 0, to: 0 });
  return { from: start, to: start, text: "", start, end };
}
function newRow(all: string, { lines, line }: NonNullable<ReturnType<typeof tableAt>>, after = lines.length - 1): Change {
  const at = lineEnd(all, lines[after]);
  return { from: at, to: at, text: `\n${emptyRow(cells(line(0)).length)}`, start: at + 3, end: at + 3 };
}
/** Enter makes a new row, and in an empty last one it leaves the table. */
function tableEnter(all: string, at: number): Change | null {
  const table = tableAt(all, at);
  if (!table) return null;
  const { lines, line, row } = table;
  if (row > 1 && row === lines.length - 1 && !line(row).replace(/[|\s]/g, "")) return { from: lines[row], to: lineEnd(all, at), text: "", start: lines[row], end: lines[row] };
  return newRow(all, table, Math.max(1, row));
}
/** Where a click in a line of a table belongs: to the text of its cell, and not to the spaces and pipes around it. */
export function inText(line: string, at: number): number {
  const all = cells(line);
  const cell = all.find((c) => at <= c.to) ?? all.at(-1);
  if (!cell) return at;
  const [from, to] = inCell(0, line, cell);
  return Math.min(Math.max(at, from), to);
}
/** Backspace at the start of a cell. It would join two of them, so it only takes away empty rows and empty tables. Null everywhere else. */
export function eraseCell(all: string, at: number): Change | null {
  const table = tableAt(all, at);
  if (!table || table.row === 1) return null;
  const { lines, line, row } = table;
  if (!/(^|(^|[^\\])\|)[ \t]*$/.test(all.slice(lines[row], at))) return null;
  const empty = (i: number) => i === 1 || !line(i).replace(/[|\s]/g, "");
  if (row && empty(row)) {
    const above = row === 2 ? 0 : row - 1;
    const start = lines[above] + inText(line(above), line(above).length);
    return { from: lines[row] - 1, to: lineEnd(all, at), text: "", start, end: start };
  }
  if (!row && lines.every((_, i) => empty(i))) return { from: lines[0], to: lineEnd(all, lines.at(-1)!), text: "", start: lines[0], end: lines[0] };
  return { from: at, to: at, text: "", start: at, end: at };
}
/** A new one under the line of the cursor. */
export function addTable(all: string, from: number): Change {
  const at = lineEnd(all, from);
  const before = !all.slice(lineStart(all, from), at).trim() ? (/\n[ \t]*\n?$|^$/.test(all.slice(0, lineStart(all, from))) ? "" : "\n") : "\n\n";
  const after = at < all.length && !/^\n[ \t]*(\n|$)/.test(all.slice(at)) ? "\n" : "";
  const text = `${before}| A | B |\n| --- | --- |\n${emptyRow(2)}\n${emptyRow(2)}`;
  return { from: at, to: at, text: `${text}${after}`, start: at + before.length + 2, end: at + before.length + 3 };
}

/** Enter at the end of an item starts the next one, and in an empty one it ends the list. Null when it's only a new line. */
export function newline(all: string, at: number): Change | null {
  const inTable = tableEnter(all, at);
  if (inTable) return inTable;
  const start = lineStart(all, at);
  const line = all.slice(start, at);
  const [item, indent, bullet, number, dot, box, text] = ITEM.exec(line) ?? [];
  const quote = /^((?:> ?)+)(.*)$/.exec(line);
  if (item === undefined && !quote) return null;
  const rest = all.slice(at, lineEnd(all, at));
  if (!(item === undefined ? quote![2] : text).trim() && !rest.trim()) return { from: start, to: at, text: "", start, end: start };
  const next = item === undefined ? quote![1] : `${indent}${bullet ?? `${+number + 1}${dot}`}${box ? " [ ]" : ""} `;
  return { from: at, to: at, text: `\n${next}`, start: at + next.length + 1, end: at + next.length + 1 };
}

/** Tab moves items under the one above, and in a table it goes to the next cell. Null outside of lists, where it goes to the next button like everywhere. */
export function indent(all: string, from: number, to: number, back: boolean): Change | null {
  const cell = nextCell(all, back ? from : to, back);
  if (cell) return cell;
  const [start, end] = [lineStart(all, from), lineEnd(all, to)];
  const lines = all.slice(start, end).split("\n");
  if (!lines.some((l) => ITEM.test(l))) return null;
  const moved = lines.map((l) => (back ? l.replace(/^(?: {1,4}|\t)/, "") : l && `    ${l}`));
  const text = moved.join("\n");
  const first = Math.max(start, from + moved[0].length - lines[0].length);
  return { from: start, to: end, text, start: first, end: Math.max(first, to + text.length - (end - start)) };
}

/** Selected words become a link to `url`, and the cursor goes to what is missing. */
export function link(all: string, from: number, to: number, url = ""): Change {
  const text = all.slice(from, to);
  if (!url && /^https?:\/\/\S+$/i.test(text)) return { from, to, text: `[](${text})`, start: from + 1, end: from + 1 };
  const made = `[${text}](${url})`;
  const at = !text ? from + 1 : url ? from + made.length : from + text.length + 3;
  return { from, to, text: made, start: at, end: at };
}
