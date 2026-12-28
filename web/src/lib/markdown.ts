import { marked, type MarkedToken } from "marked";

export type Token = MarkedToken;
export interface Block {
  /** Where it starts in the text. */
  at: number;
  token: Token;
  /** Where the letter between the brackets of each of its tasks is. */
  ticks: number[];
}

const TASK = /^((?:[ \t]|> ?|[-*+][ \t]+|\d{1,9}[.)][ \t]+)*(?:[-*+]|\d{1,9}[.)])[ \t]+\[)[ xX]\](?=\s)/;

/** Only the parser is used, and what it finds is drawn as elements. HTML from a text never gets into the page. */
export function parseMarkdown(text: string): Block[] {
  let tokens;
  try {
    tokens = marked.lexer(text, { gfm: true, breaks: true }) as Token[];
  } catch {
    // Thousands of quotes in each other. Nobody writes that, but anybody can send a link.
    return [{ at: 0, token: { type: "text", raw: text, text } as Token, ticks: [] }];
  }
  let at = 0;
  return tokens.map((token) => {
    const block = { at, token, ticks: tasks(token, at) };
    at += token.raw.length;
    return block;
  });
}

/** The parser doesn't say where they are, so they are looked up in the text. If that finds something else, nobody can tick them. */
function tasks(token: Token, at: number) {
  if (token.type !== "list" && token.type !== "blockquote") return [];
  let boxes = 0;
  marked.walkTokens([token], (t) => void (t.type === "checkbox" && boxes++));
  const found: number[] = [];
  if (boxes) for (const line of token.raw.split("\n")) {
    const start = TASK.exec(line)?.[1];
    if (start) found.push(at + start.length);
    at += line.length + 1;
  }
  return found.length === boxes ? found : [];
}

/** Only what a text may lead to: never a script, and nothing on the page that shows it. */
export function safeLink(href: string) {
  try {
    const url = new URL(unescape(href));
    return ["http:", "https:", "mailto:"].includes(url.protocol) ? url.href : null;
  } catch {
    return null;
  }
}

let decoder: HTMLTextAreaElement | undefined;
/** "&copy;" and the like. A text field makes nothing but text of it. */
export function unescape(text: string) {
  return text.replace(/&(?:#\d{1,7}|#x[\da-f]{1,6}|[a-z][a-z\d]{1,31});/gi, (entity) => {
    decoder ??= document.createElement("textarea");
    decoder.innerHTML = entity;
    return decoder.value;
  });
}
