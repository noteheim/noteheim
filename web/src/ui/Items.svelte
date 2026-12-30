<script lang="ts">
  import { tick, untrack } from "svelte";
  import { formatList, mergeRows, lines as split, pasted, retick, tidy, type Row } from "../lib/list";
  import { move as glide } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  /**
   * Editing a checklist. The items are one text field with a line for each, so everything that works in text works here
   * too: a new line, going back over it, pasting, selecting several, the keyboard of a phone. The field is see-through,
   * and what is seen are the lines under it, which have the same text in the same places.
   */
  let { body, save, start = "end" }: { body: string; save: (before: string, now: string) => void; start?: "end" | "new" | "none" } = $props();

  const EMPTY: Row = { text: "", done: false };
  /** Lines from an older app become items here, also when it has made something else of the checklist. */
  const read = (body: string) => {
    const { title, rows } = split(body);
    return { title, rows: rows.map((r): Row => ({ text: r.text, done: !!r.done })) };
  };
  /** What this and the other devices last agreed on. */
  // svelte-ignore state_referenced_locally
  let base = body;
  const first = read(untrack(() => body));
  let title = $state(first.title);
  // svelte-ignore state_referenced_locally
  if (!first.rows.length || (start === "new" && first.rows.at(-1)!.text)) first.rows.push(EMPTY);
  let rows = $state.raw<Row[]>(first.rows);
  const text = $derived(rows.map((r) => r.text).join("\n"));

  let field: HTMLTextAreaElement;
  let lines: HTMLElement;
  let name: HTMLInputElement;
  let composing = false;
  let dirty = false;
  let timer = 0;

  /** Text is saved a moment after the last key, and everything else at once. */
  function changed(wait = 0) {
    dirty = true;
    clearTimeout(timer);
    if (wait) timer = window.setTimeout(flush, wait);
    else flush();
  }
  export function flush() {
    clearTimeout(timer);
    if (!dirty) return;
    dirty = false;
    const [before, now] = [base, formatList(tidy({ title, rows }))];
    if (now === before) return;
    base = now;
    save(before, now);
  }
  $effect(() => flush);

  // Changes from other people and devices, also while somebody is typing here.
  $effect(() => {
    void body;
    untrack(absorb);
  });
  function absorb() {
    if (body === base || composing) return;
    const [was, now] = [read(base), read(body)];
    base = body;
    if (title === was.title) title = now.title;
    const merged: (Row & { from?: number })[] = mergeRows(was.rows, rows.map((r, from) => ({ ...r, from })), now.rows);
    const focused = document.activeElement === field;
    const ends = focused && [field.selectionStart, field.selectionEnd].map((at) => {
      const { line, column } = where(at);
      const to = merged.findIndex((r) => r.from === line);
      return { line: to < 0 ? Math.min(line, merged.length - 1) : to, column };
    });
    const same = merged.map((r) => r.text).join("\n") === text;
    rows = merged.length ? merged.map(({ text, done }) => ({ text, done })) : [EMPTY];
    if (ends && !same) void select(ends[0], ends[1]);
  }

  const where = (at: number) => {
    const before = field.value.slice(0, at).split("\n");
    return { line: before.length - 1, column: before.at(-1)!.length };
  };
  async function select(from: { line: number; column: number }, to = from) {
    await tick();
    const at = ({ line, column }: typeof from) => rows.slice(0, line).reduce((n, r) => n + r.text.length + 1, 0) + Math.min(column, rows[line]?.text.length ?? 0);
    field.setSelectionRange(at(from), at(to));
  }

  /** The texts of ticked items that aren't there anymore. Undo brings back only the text. */
  const gone = new Set<string>();
  function typed(e?: Event) {
    const before = new Map(rows.map((r) => [r.text, r.done]));
    rows = retick(rows, field.value.split("\n"));
    if ((e as InputEvent)?.inputType?.startsWith("history")) rows = rows.map((r) => (gone.has(r.text) && !before.has(r.text) ? { ...r, done: true } : r));
    const now = new Set(rows.map((r) => r.text));
    for (const [text, done] of before) if (text && !now.has(text)) gone[done ? "add" : "delete"](text);
    changed(1000);
  }
  function add() {
    rows = [...rows, EMPTY];
    field.focus();
    void select({ line: rows.length - 1, column: 0 }).then(() => lines.lastElementChild?.scrollIntoView({ block: "nearest" }));
  }
  function check(i: number) {
    rows = rows.with(i, { ...rows[i], done: !rows[i].done });
    changed();
  }
  function move(from: number, to: number) {
    if (to < 0 || to >= rows.length || from === to) return false;
    const next = [...rows];
    next.splice(to, 0, ...next.splice(from, 1));
    rows = next;
    return true;
  }

  function onkeydown(e: KeyboardEvent) {
    const step = { ArrowUp: -1, ArrowDown: 1 }[e.key];
    if (!step || e.isComposing) return;
    const { line, column } = where(field.selectionStart);
    if (e.altKey) {
      e.preventDefault();
      if (move(line, line + step)) (void select({ line: line + step, column }), changed(1000));
    } else if (step < 0 && !field.selectionEnd && !e.shiftKey) (e.preventDefault(), name.focus());
  }
  /** Another empty item right next to one is never what somebody wants. */
  function onbeforeinput(e: InputEvent) {
    if (e.inputType !== "insertLineBreak" && e.inputType !== "insertParagraph" && e.data !== "\n") return;
    const { line } = where(field.selectionStart);
    if (field.selectionStart === field.selectionEnd && !rows[line].text.trim()) e.preventDefault();
  }
  function onpaste(e: ClipboardEvent) {
    const items = pasted(e.clipboardData?.getData("text/plain") ?? "");
    const plain = items.map((r) => r.text).join("\n");
    if (!plain || plain === e.clipboardData!.getData("text/plain")) return; // the browser can do it
    e.preventDefault();
    const { line, column } = where(field.selectionStart);
    const [from, to, before] = [field.selectionStart, field.selectionEnd, field.value];
    const after = before.slice(0, from) + plain + before.slice(to);
    // It keeps the browser's undo history, but Safari puts everything on one line.
    document.execCommand("insertText", false, plain);
    if (field.value !== after) ((field.value = after), field.setSelectionRange(from + plain.length, from + plain.length), typed());
    rows = rows.map((r, i) => (items[i - line]?.done && (i > line || !column) ? { ...r, done: true } : r));
  }

  /** The line that is being moved by its handle. */
  let dragged = $state(-1);
  function drag(e: PointerEvent) {
    if (dragged < 0) return;
    // Where they belong, also while they are still on the way there.
    const start = lines.getBoundingClientRect().top - lines.offsetTop;
    const all = ([...lines.children] as HTMLElement[]).map((el) => ({ top: start + el.offsetTop, height: el.offsetHeight }));
    const from = dragged;
    // Further than half of the next one, otherwise two of different heights would change places all the time.
    let to = dragged;
    while (to + 1 < all.length && e.clientY > all[to + 1].top + all[to + 1].height / 2) to++;
    while (to > 0 && e.clientY < all[to - 1].top + all[to - 1].height / 2) to--;
    if (!move(dragged, to)) return;
    dragged = to;
    // A long list scrolls along.
    void tick().then(() => {
      lines.children[to]?.scrollIntoView({ block: "nearest" });
      const step = to > from ? 1 : -1;
      for (let i = from; i !== to; i += step) glide(lines.children[i], [{ transform: `translateY(${step * all[from].height}px)` }, { transform: "none" }]);
    });
  }
  const drop = () => dragged >= 0 && ((dragged = -1), changed());

  const ready = (el: HTMLTextAreaElement) => {
    field = el;
    if (untrack(() => start) === "none") return;
    // After the dialog has opened, which gives the focus to its first button.
    void tick().then(() => {
      el.focus();
      el.setSelectionRange(el.value.length, el.value.length);
      lines.lastElementChild?.scrollIntoView({ block: "nearest" });
    });
  };
</script>

<svelte:window onpagehide={flush} />
<svelte:document onvisibilitychange={flush} />

<input class="title" bind:this={name} bind:value={title} oninput={() => changed(1000)} onblur={flush} placeholder="Title" aria-label="Title" enterkeyhint="next" autocomplete="off"
  onkeydown={(e) => { if (!e.isComposing && (e.key === "Enter" || e.key === "ArrowDown") && !e.ctrlKey && !e.metaKey) (e.preventDefault(), field.focus(), field.setSelectionRange(0, 0)); }} />
<div class={["items", { dragging: dragged >= 0 }]}>
  <div bind:this={lines}>
    {#each rows as r, i}
      <div class={["line", { ticked: r.done, dragged: dragged === i }]}>
        <!-- The text keeps the focus, and a phone its keyboard. -->
        <input class="tick" type="checkbox" checked={r.done} disabled={!r.text.trim()} aria-label={r.text || "New item"} onchange={() => check(i)} onmousedown={(e) => e.preventDefault()} />
        <!-- Only for the eyes, a screen reader has the text field. -->
        <span aria-hidden="true">{r.text}</span>
        <!-- svelte-ignore a11y_no_static_element_interactions -->
        <div class="handle" aria-hidden="true" title="Move" onpointerdown={(e) => { e.preventDefault(); e.currentTarget.setPointerCapture(e.pointerId); dragged = i; }} onpointermove={drag} onpointerup={drop} onpointercancel={drop}></div>
      </div>
    {/each}
  </div>
  <!-- Enter does the same, but not everybody who gets a link knows. -->
  <button class={["add", { hidden: !rows.at(-1)!.text.trim() }]} onmousedown={(e) => e.preventDefault()} onclick={add}><Icon name="plus" size={18} />Add item</button>
  <textarea {@attach ready} value={text} aria-label="Items, one on each line" placeholder="Add an item" enterkeyhint="enter" autocapitalize="sentences" rows="1"
    oninput={typed} onblur={flush} {onkeydown} {onbeforeinput} {onpaste} oncompositionstart={() => (composing = true)} oncompositionend={() => ((composing = false), absorb())}></textarea>
</div>

<style>
  .title { flex: none; width: 100%; height: 44px; padding: 0 12px 0 14px; border: 0; outline: 0; background: none; font-size: 20px; font-weight: 650; }
  /* Where it can, it fills the page, so a tap under the last item goes to its end. */
  .items { --left: 46px; --right: 40px; flex: 1 0 auto; position: relative; padding-bottom: 8px; line-height: 30px; }
  .line { position: relative; min-height: 30px; scroll-margin-block: 60px; }
  /* Otherwise the lines of a long item look like several. */
  .line + .line::before { content: ""; position: absolute; inset: 0 14px auto var(--left); height: 1px; background: var(--line); }
  .line, textarea { padding: 0 var(--right) 0 var(--left); }
  .line span, textarea { white-space: pre-wrap; overflow-wrap: anywhere; word-break: normal; letter-spacing: normal; tab-size: 4; }
  .line span { display: block; min-height: 30px; transition: color 0.12s; }
  .ticked span { color: var(--quiet); text-decoration: line-through; }
  .tick { position: absolute; z-index: 1; left: 14px; top: 5px; }
  /* Easier to hit than it looks. */
  .tick::after { content: ""; position: absolute; inset: -7px -10px -7px -14px; }
  .tick:disabled { opacity: 0.45; }
  textarea { position: absolute; inset: 0; width: 100%; height: 100%; margin: 0; border: 0; outline: 0; background: none; color: transparent; resize: none; overflow: hidden; line-height: inherit; }
  textarea::placeholder { color: var(--quiet); }
  /* WebKit on iPhones adds 3 px on both sides of the text by itself. */
  @supports (-webkit-touch-callout: none) { textarea { padding-inline: calc(var(--left) - 3px) calc(var(--right) - 3px); } }
  .add { position: relative; z-index: 1; display: flex; align-items: center; gap: 13px; padding: 0 14px 0 15px; border: 0; background: none; color: var(--quiet); font: inherit; cursor: pointer; }
  .add.hidden { visibility: hidden; }
  .handle { position: absolute; z-index: 1; inset: 0 0 auto auto; width: 40px; height: 30px; cursor: grab; touch-action: none; opacity: 0.55; padding: 6px 14px; background: radial-gradient(circle, var(--quiet) 1.4px, transparent 1.8px) 0 0 / 6px 6px content-box; }
  .dragging .handle { cursor: grabbing; }
  .dragged { background: color-mix(in srgb, var(--marigold) 26%, transparent); }
  .line:only-child .handle { display: none; }
  @media (hover: hover) { .handle { opacity: 0; } .line:hover .handle, .dragged .handle { opacity: 0.8; } }
  @media (pointer: coarse) {
    .items { line-height: 36px; }
    .line, .line span { min-height: 36px; }
    .tick { top: 8px; }
    .handle { height: 36px; padding-block: 9px; }
  }
</style>
