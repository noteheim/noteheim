import { flip } from "svelte/animate";
import { cubicOut } from "svelte/easing";
import { slide as height } from "svelte/transition";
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
  /** A new object each time, so that the same words said twice are seen twice. */
  toast = $state.raw<{ text: string } | null>(null);
  /** Reminders that have just rung. What the app says about something else doesn't replace them. */
  rung = $state.raw<{ text: string }[]>([]);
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
    this.toast = { text };
    clearTimeout(this.timer);
    this.timer = window.setTimeout(() => (this.toast = null), ms);
  }

  ring(text: string) {
    this.rung = [...this.rung, { text }];
    setTimeout(() => (this.rung = this.rung.slice(1)), 60_000);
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

/* ---------- Motion ---------- */

/** The rule in app.css stops only what is in CSS. */
const still = matchMedia("(prefers-reduced-motion: reduce)");

export const move = (el: Element, keyframes: Keyframe[] | PropertyIndexedKeyframes, duration = 180) =>
  still.matches ? undefined : el.animate(keyframes, { duration, easing: "cubic-bezier(0.2, 0.9, 0.3, 1)" });

/** The next step of the same dialog comes in from the side, by as many pixels. */
export const slide = (el: HTMLElement, from: number) => move(el, [{ opacity: 0, transform: `translateX(${from}px)` }, { opacity: 1, transform: "none" }]);

/** A transition for what takes up space between other things: they make room for it, and close the gap after it. */
export const grow = (el: Element) => height(el, { duration: still.matches ? 0 : 180, easing: cubicOut });

/** For `animate:`, the others move to where they are after something was added or removed. */
export const shift = (el: Element, at: { from: DOMRect; to: DOMRect }) => flip(el, at, { duration: still.matches ? 0 : 180 });

/** A transition for what is over other things or takes the place of something. */
export const fade = (_: Element) => ({ duration: still.matches ? 0 : 130, css: (t: number) => `opacity: ${t}` });

/** An open dialog covers everything outside of it, so the toasts have to be inside. */
export function onTop(toasts: Element) {
  const top = [...document.querySelectorAll("dialog[open]")].at(-1) ?? document.getElementById("app")!;
  // Moving starts the animations again, so only when it's somewhere else.
  if (toasts.parentNode !== top) top.append(toasts);
}

/** The transition of every dialog, as `out:leave|global`. It's closed at once, and app.css fades what is left of it. */
export function leave(dialog: HTMLDialogElement) {
  if (dialog.open) dialog.close();
  dialog.setAttribute("aria-hidden", "true");
  const toasts = dialog.querySelector(".toasts");
  if (toasts) {
    for (const t of toasts.querySelectorAll<HTMLElement>(".toast")) t.style.animation = "none";
    onTop(toasts);
  }
  return { duration: still.matches ? 0 : 140 };
}

/** A dialog whose content changes gets its new height gradually. */
export function smooth(dialog: HTMLDialogElement) {
  /** The height that was last on the screen. */
  let shown = 0;
  let moving: (Animation | undefined)[] = [];
  const size = new ResizeObserver(() => (shown = dialog.offsetHeight));
  const content = new MutationObserver(() => {
    moving.forEach((a) => a?.cancel());
    const height = dialog.offsetHeight;
    if (!dialog.open || !shown || Math.abs(height - shown) < 2) return;
    moving = [move(dialog, { height: [`${shown}px`, `${height}px`], overflow: ["hidden", "hidden"] })];
    // Without a scrollbar on the way, unless there is one in the end.
    const page = dialog.querySelector(".page");
    if (page && page.scrollHeight <= page.clientHeight) moving.push(move(page, { overflow: ["hidden", "hidden"] }));
  });
  size.observe(dialog);
  content.observe(dialog, { childList: true, characterData: true, subtree: true });
  return () => (size.disconnect(), content.disconnect());
}
