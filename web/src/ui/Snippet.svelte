<script lang="ts">
  import type { EditorView } from "@codemirror/view";
  import { tick, untrack } from "svelte";
  import { isDesktop, uuid } from "../lib/api";
  import { getMessage } from "../lib/db";
  import { copy, openLink, saveText } from "../lib/platform";
  import { fileName, formatSnippet, mergeText, parseSnippet, toggle, type Snippet } from "../lib/snippet";
  import { addTable, link, mark, prefix, type Change } from "../lib/typing";
  import { store } from "../lib/store.svelte";
  import { dropDraft, editList, keepDraft, remove, send } from "../lib/outbox";
  import { fade, leave, ui } from "../lib/ui.svelte";
  import Icon, { type IconName } from "./Icon.svelte";

  /** A snippet to read and to write. It's saved while it's open. Without an id it's a new one, which may start with a text. */
  let { id: old, body: first = "#\n\n", write = false }: { id?: string; body?: string; write?: boolean } = $props();
  const opened = ui.snippet;
  // svelte-ignore state_referenced_locally
  const id = old ?? uuid();
  const note = $derived(store.visible.find((m) => m.id === id));
  const op = $derived(store.pending(id));
  const read = (body: string): Snippet => parseSnippet(body = body.replace(/\r\n?/g, "\n")) ?? { title: "", text: body };

  /** What this and the other devices last agreed on, null before the first time. */
  let base = untrack(() => (old ? (note?.body ?? first) : null));
  const start = read(untrack(() => base ?? first));
  let title = $state(start.title);
  let text = $state(start.text);
  // svelte-ignore state_referenced_locally
  let writing = $state(write || !old);

  let dialog: HTMLDialogElement;
  let page = $state<HTMLElement>();
  let name = $state<HTMLInputElement>();
  /** It's only loaded for writing, or in advance while somebody reads. */
  let editing = $state.raw<typeof import("../lib/editor")>();
  void import("../lib/editor").then((m) => (editing = m));
  /** The field. It stays when somebody goes to read, with what can be undone. */
  let view = $state.raw<EditorView>();
  /** What to select as soon as the field is there. */
  let select: [from: number, to?: number] | undefined;

  /* ---------- Saving ---------- */

  /** Every save counts, on the server and in the battery of all other devices. In between, the text is safe in this browser. */
  const AFTER = 3000;
  const EVERY = 20_000;
  let dirty = $state(false);
  let [since, saved, timer, drafting] = [0, 0, 0, 0];
  const now = () => formatSnippet({ title, text });
  const blank = () => !title.trim() && !text.trim();

  function changed() {
    const at = Date.now();
    dirty = true;
    since ||= at;
    clearTimeout(timer);
    timer = window.setTimeout(flush, Math.max(0, Math.min(Math.max(AFTER, saved + EVERY - at), since + EVERY - at)));
    drafting ||= window.setTimeout(() => {
      drafting = 0;
      if (dirty) keepDraft({ id, base, body: now() });
      count();
    }, 300);
  }
  function flush() {
    clearTimeout(timer);
    if (!dirty) return;
    const [before, body] = [base, now()];
    dirty = false;
    since = 0;
    if (before === null && blank()) return dropDraft();
    saved = Date.now();
    if (before !== body) {
      keepDraft({ id, base: before, body }); // until the outbox has it on the disk
      base = body;
      if (before === null) send(body, [], id);
      else editList(id, before, body);
    }
    dropDraft();
  }
  $effect(() => flush);
  if (untrack(() => !old && !blank())) changed();

  let words = $state(0);
  const count = () => (words = text.match(/[\p{L}\p{N}][\p{L}\p{N}\p{M}'’-]*/gu)?.length ?? 0);
  untrack(count);
  const status = $derived(op?.error ? op.error : !dirty && !op ? (base === null ? "" : "Saved") : store.online || store.local ? "Saving…" : "Saved on this device");

  /* ---------- Changes from other devices, also while somebody writes here ---------- */

  let seen = false;
  $effect(() => {
    const body = note?.body;
    untrack(() => {
      if (body !== undefined) return void ((seen = true), absorb(body));
      if (seen) void getMessage(id).then((m) => (m && !m.deleted) || note || gone());
    });
  });
  function absorb(body: string) {
    if (base === null || body === base || view?.composing) return;
    const [was, theirs] = [read(base), read(body)];
    base = body;
    if (title === was.title) title = theirs.title;
    put(mergeText(was.text, text, theirs.text));
  }
  function put(next: string) {
    if (next === text) return;
    if (view) return editing!.absorb(view, next);
    text = next;
    count();
  }
  function gone() {
    if (dirty) send(now()); // under a new id, so it isn't deleted too
    ui.say(dirty ? "This snippet was deleted on another device. What you wrote is a new note." : "This snippet was deleted");
    dirty = false;
    dropDraft();
    dialog.close();
  }

  /* ---------- Reading and writing ---------- */

  let last = $state(0);
  /** The keyboard goes to the text, and the cursor to a place in it. */
  function focus(from: number, to = from) {
    if (view) editing!.show(view, Math.min(from, text.length), Math.min(to, text.length));
    else select = [from, to];
  }
  const field = (el: HTMLElement) => {
    untrack(() => {
      view = editing!.editor(el, text, {
        changed(next, remote) {
          text = next;
          if (remote) count();
          else changed();
        },
        up: () => name!.focus(),
        idle: () => note && absorb(note.body),
        visit: (url) => (isDesktop ? openLink(new MouseEvent("click"), url) : window.open(url, "_blank", "noopener,noreferrer")),
      });
      if (select) focus(...select);
    });
    const size = new ResizeObserver(() => editing!.keepInSight(view!));
    size.observe(el);
    return () => (size.disconnect(), view!.destroy(), (view = undefined));
  };
  async function turn() {
    if (writing) {
      last = view?.state.selection.main.from ?? 0;
      writing = false;
      await tick();
      await import("./Markdown.svelte").then(() => tick());
      // Where the cursor was.
      const at = last;
      const blocks = [...page!.querySelectorAll<HTMLElement>("[data-at]")];
      const el = blocks.findLast((b) => Number(b.dataset.at) <= at);
      if (el && el !== blocks[0]) el.scrollIntoView({ block: "center" });
      page!.focus();
    } else {
      const top = page!.getBoundingClientRect();
      let [from, to] = [-1, 0];
      for (const b of page!.querySelectorAll<HTMLElement>("[data-at]")) {
        const box = b.getBoundingClientRect();
        if (box.top >= top.bottom) break;
        if (box.bottom > top.top + 20 && from < 0) from = Number(b.dataset.at);
        to = Number(b.dataset.at);
      }
      from = Math.max(0, from);
      const at = last >= from && last <= to ? last : from;
      writing = true;
      await tick();
      focus(at);
    }
  }
  function check(at: number) {
    const now = toggle(text, at);
    if (view) return view.dispatch({ changes: { from: at, to: at + 1, insert: now[at] } });
    text = now;
    changed();
  }

  const change = (f: (all: string, from: number, to: number) => Change | null) => view && (editing!.change(view, f), view.focus());
  const TOOLS: [icon: IconName | "B" | "I", name: string, run: () => unknown][] = [
    ["B", "Bold", () => change((a, f, t) => mark(a, f, t, "**"))],
    ["I", "Italic", () => change((a, f, t) => mark(a, f, t, "_"))],
    ["text", "Heading", () => change((a, f, t) => prefix(a, f, t, "heading"))],
    ["list", "List", () => change((a, f, t) => prefix(a, f, t, "list"))],
    ["checklist", "Task", () => change((a, f, t) => prefix(a, f, t, "task"))],
    ["quote", "Quote", () => change((a, f, t) => prefix(a, f, t, "quote"))],
    ["link", "Link", () => change(link)],
    ["table", "Table", () => change(addTable)],
    ["code", "Code", () => change((a, f, t) => (a.slice(f, t).includes("\n") ? { from: f, to: t, text: `\`\`\`\n${a.slice(f, t)}\n\`\`\``, start: f + 3, end: f + 3 } : mark(a, f, t, "`")))],
  ];

  function onkeys(e: KeyboardEvent) {
    if (!(e.ctrlKey || e.metaKey) || e.altKey || e.shiftKey || e.isComposing) return;
    const run = { e: turn, s: flush, enter: () => dialog.close() }[e.key.toLowerCase()];
    if (run) (e.preventDefault(), void run());
  }

  /* ---------- What can be done with it ---------- */

  /** Without a title there is nothing above the text either. */
  const whole = () => (title.trim() ? now() : text);
  const actions: [IconName, string, () => unknown][] = [
    ["copy", "Copy", async () => (await copy(whole()), ui.say("Copied"))],
    ["download", "Save as .md", () => saveText(fileName(title), whole())],
  ];
  const share = () => (flush(), (ui.sharing = note!));

  function onclose() {
    flush();
    if (!old && base !== null && blank()) remove(id);
    if (ui.snippet === opened) ui.snippet = null; // the next one may be open already
  }
  const open = (d: HTMLDialogElement) => {
    dialog = d;
    d.showModal();
    untrack(() => {
      if (!writing) return void page!.focus();
      if (!title && (old || !text)) return void name!.focus();
      focus(text.length);
    });
  };
</script>

<svelte:window onpagehide={flush} />
<svelte:document onvisibilitychange={flush} />

<dialog aria-label={title || "Snippet"} {@attach open} out:leave|global {onclose} onkeydown={onkeys} onpointerdown={(e) => e.target === dialog && dialog.close()}>
  <header>
    <button class="icon-button" aria-label="Close" onclick={() => dialog.close()}><Icon name="close" /></button>
    <span></span>
    {#each actions as [icon, label, run]}<button class="icon-button" aria-label={label} title={label} disabled={!title && !text} onclick={run}><Icon name={icon} size={22} /></button>{/each}
    {#if !store.local}<button class="icon-button" aria-label="Public link" title="Public link" disabled={!note?.seq} onclick={share}><Icon name="link" size={22} /></button>{/if}
    <button class={writing ? "secondary" : "primary"} title="{writing ? 'Read' : 'Edit'} (Ctrl+E)" onmousedown={(e) => e.preventDefault()} onclick={turn}><Icon name={writing ? "read" : "edit"} size={18} />{writing ? "Read" : "Edit"}</button>
  </header>
  {#if writing}
    <div class="tools" in:fade role="toolbar" aria-label="Formatting">
      <!-- The text keeps the focus, and a phone its keyboard. -->
      {#each TOOLS as [icon, label, run]}<button class="icon-button" aria-label={label} title={label} onmousedown={(e) => e.preventDefault()} onclick={run}>
        {#if icon === "B"}<b>B</b>{:else if icon === "I"}<i>I</i>{:else if label === "Heading"}<b>H</b>{:else}<Icon name={icon} size={21} />{/if}
      </button>{/each}
    </div>
    <input class="title" in:fade bind:this={name} bind:value={title} oninput={changed} placeholder="Title" aria-label="Title" enterkeyhint="next" autocomplete="off"
      onkeydown={(e) => { if (!e.isComposing && (e.key === "Enter" || e.key === "ArrowDown") && !e.ctrlKey && !e.metaKey) (e.preventDefault(), focus(0)); }} />
  {/if}
  {#if editing && (writing || view)}<div class="write" hidden={!writing} {@attach field}></div>{:else if writing}<div class="write"></div>{/if}
  {#if !writing}
    <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
    <div class="page" in:fade bind:this={page} tabindex="0" role="document">
      {#if title}<h1>{title}</h1>{/if}
      {#if text.trim()}{#await import("./Markdown.svelte")}<p class="wait">{text.slice(0, 3000)}</p>{:then { default: Markdown }}<Markdown {text} tick={check} start={last} />{/await}
      {:else}<p class="empty">Nothing here yet</p>{/if}
    </div>
  {/if}
  <footer><span>{words.toLocaleString()} {words === 1 ? "word" : "words"}</span><span class={{ danger: op?.error }} role="status">{status}</span></footer>
</dialog>

<style>
  /* Not in percents of what is inside, or a scrollbar would move the text and not its title. */
  dialog { --side: max(24px, (min(100vw - 32px, 860px) - 680px) / 2); width: min(100% - 32px, 860px); max-width: none; height: calc(100dvh - 2 * min(5dvh, 44px)); max-height: none; padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); overflow: hidden; outline: none; }
  dialog { display: flex; flex-direction: column; }
  header { flex: none; display: flex; align-items: center; padding: 8px 12px 4px 6px; }
  header span { flex: 1; }
  header :is(.primary, .secondary) { display: flex; align-items: center; gap: 7px; min-height: 40px; margin-left: 8px; padding: 0 16px 0 13px; font-weight: 600; }
  .icon-button:disabled { opacity: 0.35; cursor: default; background: none; }
  .tools { flex: none; display: flex; padding: 0 calc(var(--side) - 13px) 2px; overflow-x: auto; scrollbar-width: none; }
  .tools b, .tools i { font-size: 18px; line-height: 1; }
  .tools i { font-family: Georgia, "Times New Roman", serif; font-size: 20px; }
  .title { flex: none; width: 100%; height: 48px; padding: 6px var(--side) 0; border: 0; outline: 0; background: none; font-size: 26px; font-weight: 650; }
  .title::placeholder { color: var(--quiet); }
  .write { flex: 1; min-height: 0; animation: appear 0.13s; }
  .write[hidden] { display: none; }
  .write { --mono: 14px/1.6 ui-monospace, "SF Mono", Menlo, Consolas, monospace; --step: 1.6em; }
  .write :global {
    .cm-editor { height: 100%; outline: none; }
    .cm-scroller { overflow: hidden auto; overscroll-behavior: contain; font: inherit; line-height: 1.6; }
    .cm-content { min-width: 0; padding: 10px 0 40px; font-size: 17px; caret-color: var(--link); user-select: text; }
    .cm-line { padding: 0 var(--side); }
    /* As much space as there is between two blocks while reading. */
    .cm-gap { line-height: 0.75em; }
    .cm-gap-above { line-height: 1.2em; }
    .cm-placeholder, .cm-quiet, .cm-quiet * { color: var(--quiet); }
    .cm-bold { font-weight: 650; }
    .cm-italic { font-style: italic; }
    .cm-struck { text-decoration: line-through; }
    .cm-anchor { color: var(--link); text-decoration: underline; text-underline-offset: 2px; cursor: pointer; }
    .cm-inline { padding: 2px 5px; border-radius: 5px; background: var(--field); font: var(--mono); }
    :is(.cm-h1, .cm-h2, .cm-h3, .cm-h4, .cm-h5, .cm-h6) { line-height: 1.35; font-weight: 650; }
    .cm-h1 { font-size: 1.4em; }
    .cm-h2 { font-size: 1.22em; }
    .cm-h3 { font-size: 1.08em; }
    /* The sign hangs in front of the text, also when that has more lines. */
    .cm-item { padding-left: calc(var(--side) + var(--quoted, 0px) + var(--depth) * var(--step)); }
    .cm-hang { text-indent: calc(var(--depth) * -1 * var(--step)); }
    :is(.cm-space, .cm-sign) { display: inline-block; text-indent: 0; white-space: pre; }
    .cm-space { width: calc(var(--depth) * var(--step)); overflow: hidden; vertical-align: bottom; }
    .cm-sign { min-width: var(--step); color: var(--quiet); }
    .cm-sign .tick { vertical-align: -4px; margin: 0; }
    .cm-quote { --quoted: 17px; padding-left: calc(var(--side) + var(--quoted) + var(--depth, 0) * var(--step)); color: var(--quiet); background: linear-gradient(var(--marigold) 0 0) var(--side) / 3px 100% no-repeat; }
    .cm-rule { background: linear-gradient(var(--line) 0 0) center / calc(100% - 2 * var(--side)) 1px no-repeat; }
    /* The background is only as wide as the text. */
    .cm-code { position: relative; z-index: 0; padding: 0 calc(var(--side) + 14px) 0 calc(var(--side) + 14px + var(--depth, 0) * var(--step)); font: var(--mono); tab-size: 4; }
    .cm-code::before { content: ""; position: absolute; z-index: -1; inset: 0 var(--side) 0 calc(var(--side) + var(--depth, 0) * var(--step)); background: var(--field); }
    .cm-code-first::before { border-radius: 10px 10px 0 0; }
    .cm-code-last::before { border-radius: 0 0 10px 10px; }
    .cm-code-first.cm-code-last::before { border-radius: 10px; }
    .cm-language { float: right; font-size: 12px; color: var(--quiet); }
    /* The cells of a column are as wide as the widest of them, or less when the page is narrow. */
    .cm-row { display: flex; font-size: 15px; }
    .cm-row > .cm-widgetBuffer { flex: none; width: 0; }
    .cm-cell { flex: 0 1 var(--width); min-width: 0; box-sizing: border-box; padding: 6px 8px; border: solid var(--line); border-width: 0 1px 1px 0; overflow-wrap: anywhere; text-indent: 0; }
    .cm-cell:not(.cm-cell ~ *) { border-left-width: 1px; }
    .cm-head .cm-cell { border-top-width: 1px; font-weight: 600; background: color-mix(in srgb, var(--ink) 4%, transparent); }
    .cm-under { height: 0; overflow: hidden; }
    .cm-raw { font: var(--mono); }
  }
  .page { flex: 1; min-height: 0; padding: 14px var(--side) 48px; overflow: hidden auto; overscroll-behavior: contain; font-size: 17px; outline: none; user-select: text; }
  h1 { margin: 0 0 14px; font-size: 28px; line-height: 1.25; font-weight: 650; overflow-wrap: anywhere; text-wrap: balance; }
  .wait { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.55; }
  .empty { color: var(--quiet); }
  footer { flex: none; display: flex; justify-content: space-between; gap: 16px; padding: 6px 16px calc(7px + env(safe-area-inset-bottom)); border-top: 1px solid var(--line); font-size: 13px; color: var(--quiet); font-variant-numeric: tabular-nums; }
  @media (max-width: 700px) {
    /* The visible part of the screen, without the keyboard. */
    dialog { --side: 18px; width: 100%; height: var(--height, 100dvh); margin: 0; border-radius: 0; padding-top: env(safe-area-inset-top); }
    /* Next to the keyboard, where the thumbs are. */
    .tools { order: 1; justify-content: space-between; padding: 2px 6px; border-top: 1px solid var(--line); }
    .tools .icon-button { width: 40px; }
    footer { order: 2; }
    :global(.keyboard) footer { display: none; }
    header { padding-right: 10px; }
  }
</style>
