import type { FileInfo, Message } from "./types";

/** Screen state shared between components. None of it is stored. */
class Ui {
  editing = $state.raw<Message | null>(null);
  selected = $state.raw<Set<string>>(new Set());
  menu = $state.raw<{ message: Message; file?: FileInfo; x: number; y: number } | null>(null);
  viewing = $state.raw<FileInfo | null>(null);
  /** The checklist that is being edited. Without an id it's a new one, and `add` starts a new item in it. */
  list = $state.raw<{ id?: string; add?: boolean } | null>(null);
  /** The question for a new poll is open. */
  poll = $state(false);
  /** The id of the poll whose options can be deleted. */
  pruning = $state("");
  /** The snippet that is open. Without an id it's a new one. */
  snippet = $state.raw<{ id?: string; body?: string; write?: boolean } | null>(null);
  /** The file, location, checklist, snippet or poll whose public link is open. */
  sharing = $state.raw<FileInfo | Message | null>(null);
  /** The table of plans is open, "links" when somebody wanted a public link, "live" a long live location, "lists" a link to change a checklist. */
  plans = $state.raw<"" | "links" | "live" | "lists" | null>(null);
  /** The question which location to send is open. */
  locating = $state(false);
  /** Maps are there right away, and not only after a tap. */
  maps = $state(localStorage.getItem("maps") !== "tap");
  /** The question what to do when the account's space is full. */
  full = $state(false);
  /** "speech" opens them at the transcripts. */
  settings = $state<boolean | "speech">(false);
  reminding = $state.raw<Message | null>(null);
  /** The id of a note to scroll to, as soon as it is here. */
  reveal = $state("");
  /** The version that the desktop app can be updated to. */
  update = $state("");
  updating = $state(false);
  toast = $state("");
  highlight = $state("");
  asking = $state.raw<{ text: string; yes: string; danger: boolean; answer: (ok: boolean) => void } | null>(null);

  /** Opens the editor of a checklist. */
  openList(list: { id?: string; add?: boolean }) {
    // An iPhone only shows the keyboard right after a tap, and keeps it when another field gets the focus.
    if (!list.id || list.add) document.querySelector<HTMLElement>("footer textarea")?.focus();
    this.list = list;
  }

  openSnippet(snippet: { id?: string; body?: string; write?: boolean }) {
    if (!snippet.id || snippet.write) document.querySelector<HTMLElement>("footer textarea")?.focus(); // the same as above
    this.snippet = snippet;
  }

  private timer = 0;
  say(text: string, ms = 3500) {
    this.toast = text;
    clearTimeout(this.timer);
    this.timer = window.setTimeout(() => (this.toast = ""), ms);
  }

  /** Instead of confirm(), which the macOS app's webview answers with "no" without showing anything. */
  ask(text: string, yes: string, danger = true) {
    return new Promise<boolean>((resolve) => {
      this.asking = { text, yes, danger, answer: (ok) => ((this.asking = null), resolve(ok)) };
    });
  }

  toggle(id: string) {
    const s = new Set(this.selected);
    if (!s.delete(id)) s.add(id);
    this.selected = s;
  }
}

export const ui = new Ui();

/** The next step of the same dialog comes in from the side, by as many pixels. */
export function slide(el: HTMLElement, from: number) {
  if (matchMedia("(prefers-reduced-motion: reduce)").matches) return;
  el.animate([{ opacity: 0, transform: `translateX(${from}px)` }, { opacity: 1, transform: "none" }], { duration: 180, easing: "cubic-bezier(0.2, 0.9, 0.3, 1)" });
}
