<script lang="ts">
  import { flushSync, onMount, tick, untrack } from "svelte";
  import type { Edits } from "../lib/edit";
  import { blur, estimate, formatDuration, formatSize, isVideo, pick, transparent, type Prepared } from "../lib/media";
  import { isTouch, onNativeFiles, pastedFiles, sharedContent } from "../lib/platform";
  import { parsePlace } from "../lib/geo";
  import { parseList } from "../lib/list";
  import { parsePoll } from "../lib/poll";
  import { formatSnippet, isLong, isSnippet, toSnippet } from "../lib/snippet";
  import { getMessage } from "../lib/db";
  import { store } from "../lib/store.svelte";
  import { wrote } from "../lib/speech.svelte";
  import { edit, send } from "../lib/outbox";
  import type { Message } from "../lib/types";
  import { fade, grow, move, shift, ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";
  import Memo from "./Memo.svelte";
  import Popup from "./Popup.svelte";

  let { signIn }: { signIn: () => void } = $props();

  let text = $state(localStorage.getItem("draft") ?? "");
  /** `original` is what was added, `clear` if it's transparent, and `source` is the same with the changes from the editor. `quality`: what a video is compressed to, by the pixels of the shorter side. */
  interface Staged { p: Prepared; url: string; original: File; source: File; edits?: Edits; clear: boolean; quality: number | "original" }
  let staged = $state.raw<Staged[]>([]);
  /** Not remembered, so that nobody sends large files forever because of one. */
  let compress = $state(true);
  let sizing = $state.raw<Staged | null>(null);
  let changing = $state.raw<Staged | null>(null);
  let preparing = $state(0);
  /** Photos whose changes are being made. Opened now, they would still be without them. */
  let redone = $state.raw<Staged[]>([]);
  let dragging = $state(false);
  let picker = $state(false);
  let recording = $state(false);
  /** Where the menu of the plus is open. */
  let adding = $state.raw<{ x: number; y: number } | null>(null);
  let input: HTMLTextAreaElement;
  /** Is there when something is staged. */
  let tools: typeof import("../lib/prepare");
  let chooser: HTMLInputElement;
  let draft = "";
  /** The change that was being written when the app was closed. */
  let unfinished: { id: string; text: string; base?: string } | null = JSON.parse(localStorage.getItem("edit") ?? "null");

  const total = (sizes: number[]) => formatSize(sizes.reduce((a, b) => a + b, 0));
  /** What becomes of a video. Those that browsers can't read are always converted. */
  const shapeOf = ({ p, quality }: Staged) => (quality === "original" ? undefined : pick(p, quality)) ?? (p.shapes![0]?.native && p.shapes![0]);
  const sizeOf = (s: Staged) => {
    const to = s.p.kind === "video" && shapeOf(s);
    return to ? Math.min(s.source.size, estimate(to, s.p.info.duration!)) : s.p.file.size;
  };
  const isFile = (s: Staged) => !!s.p.kind && !compress;
  const seen = $derived(staged.filter((s) => s.p.kind));
  const videos = $derived(seen.filter((s) => s.p.kind === "video"));
  const what = $derived([seen.length > videos.length && "images", videos.length && "videos"].filter(Boolean).join(" and "));
  const before = $derived(total(seen.map((s) => s.source.size)));
  const after = $derived(total(seen.map(sizeOf)));

  function resize(old: Staged, short?: number) {
    sizing = null;
    // Only a size is remembered, so that nobody sends large files forever because of one.
    if (short) localStorage.setItem("video", String(short));
    staged = staged.map((s) => (s.p === old.p ? { ...s, quality: short ?? "original" } : s));
  }

  async function poll() {
    if (!store.local) return void (ui.poll = true);
    if (await ui.ask("Polls need an account, so that other people can vote. Your notes will move to it.", "Set up sync", false)) signIn();
  }

  const ready = $derived(!preparing && (!!text.trim() || staged.length > 0));

  $effect(() => {
    if (ui.editing) localStorage.setItem("edit", JSON.stringify({ id: ui.editing.id, text, base }));
    else localStorage.setItem("draft", text);
  });

  // Older browsers don't know field-sizing, and the text would scroll in a single line.
  const grows = CSS.supports("field-sizing", "content");
  let tall = 0;
  let growing: Animation | undefined;
  $effect(() => {
    void text;
    growing?.cancel();
    if (!grows) {
      input.style.height = "0";
      input.style.height = `${input.scrollHeight}px`;
    }
    const now = input.offsetHeight;
    if (tall && now !== tall) growing = move(input, { height: [`${tall}px`, `${now}px`] }, 150);
    tall = now;
  });

  // Starting an edit sets the draft aside, and gives it back afterwards.
  let edited: Message | null = null;
  /** What the note said when the change was started. Another device may write in it meanwhile. */
  let base = $state("");
  $effect(() => {
    const m = ui.editing;
    if (m && m.id !== edited?.id) {
      if (!edited) draft = text;
      else if (untrack(keep)) ui.say("Your change of the other note was saved");
      edited = m;
      const before = unfinished?.id === m.id ? unfinished : null;
      base = before?.base ?? m.body;
      text = before?.text ?? m.body;
      unfinished = null;
      void tick().then(() => (input.focus(), input.setSelectionRange(text.length, text.length)));
    } else if (!m && edited) {
      edited = null;
      text = draft;
      localStorage.removeItem("edit");
    }
  });

  /** Saves the change. False if there is none. */
  function keep() {
    const body = text.trim();
    if (!edited || body === base || !(body || edited.files.length)) return false;
    edit(edited.id, base, body);
    return true;
  }

  const join = (a: string, b: string) => (a ? `${a}\n${b}` : b);
  async function goOn() {
    if (!unfinished) return;
    const { id, text: body } = unfinished;
    const old = store.notes.find((m) => m.id === id) ?? (await getMessage(id));
    const m = store.overlay(old && !old.deleted ? [old] : []).find((m) => m.id === id);
    if (m && m.body !== body.trim()) ui.editing = m;
    else {
      unfinished = null;
      localStorage.removeItem("edit");
      if (!m && body.trim()) text = join(text, body); // it was deleted meanwhile
    }
    await tick();
  }

  async function add(files: File[]) {
    if (!files.length) return;
    if (!ui.editing) store.archive = null; // new notes are in the chat
    if (ui.editing) ui.say("Files go in a new note, after you save or cancel this change", 5000);
    preparing++;
    try {
      // One after another: decoding many photos at once can exhaust a phone's memory.
      for (const f of files) {
        staged = [...staged, await stage(f, f)];
      }
    } finally {
      preparing--;
    }
    if (!isTouch) input.focus();
  }

  async function stage(original: File, source: File, edits?: Edits, clear?: boolean): Promise<Staged> {
    tools = await import("../lib/prepare");
    const p = await tools.prepare(source);
    return { p, url: p.info.width && !(isVideo(p.info) && !p.thumb) ? URL.createObjectURL(p.thumb ?? p.file) : "", original, source, edits, quality: Number(localStorage.getItem("video")) || 720, clear: clear ?? transparent(p.info.thumbhash) };
  }

  async function changed(old: Staged, result: { file: File; edits: Edits } | null) {
    changing = null;
    if (!result && !old.edits) return;
    preparing++;
    redone = [...redone, old];
    try {
      const now = await stage(old.original, result?.file ?? old.original, result?.edits, old.clear);
      staged = staged.map((s) => (s === old ? now : s));
      URL.revokeObjectURL(old.url);
    } finally {
      preparing--;
      redone = redone.filter((s) => s !== old);
    }
  }

  function unstage(id: string) {
    staged = staged.filter((s) => {
      if (s.p.info.id === id) URL.revokeObjectURL(s.url);
      return s.p.info.id !== id;
    });
  }

  function submit() {
    if (ui.editing) {
      keep();
      ui.editing = null;
      return;
    }
    if (!ready) return;
    const body = text.trim();
    // Ten to an album, like a contact sheet. The text belongs to the first.
    const groups = [];
    for (let i = 0; i < staged.length; i += 10) groups.push(staged.slice(i, i + 10).map((s) => (isFile(s) ? tools.plain(s.source) : s.p.kind === "video" ? { ...s.p, shrink: shapeOf(s) } : s.p)));
    if (groups.length) groups.forEach((g, i) => wrote(send(i ? "" : body, g), g));
    else send(body);
    staged.forEach((s) => URL.revokeObjectURL(s.url));
    staged = [];
    compress = true;
    text = "";
    picker = false;
    input.focus();
  }

  function expand() {
    const body = formatSnippet(toSnippet(text));
    text = "";
    ui.openSnippet({ body });
  }

  function onkeydown(e: KeyboardEvent) {
    if (e.isComposing) return;
    if (e.key === "Enter" && !e.shiftKey && (!isTouch || e.metaKey || e.ctrlKey)) {
      e.preventDefault();
      submit();
    } else if (e.key === "Escape" && ui.editing) {
      e.stopPropagation();
      ui.editing = null;
    } else if (e.key === "ArrowUp" && !text && !ui.editing && !staged.length) {
      const last = store.visible.findLast((m) => m.body && !parsePlace(m.body) && !parsePoll(m.body));
      if (!last) return;
      e.preventDefault();
      if (!last.files.length && parseList(last.body)) ui.openList({ id: last.id, add: true });
      else if (!last.files.length && isSnippet(last.body)) ui.openSnippet({ id: last.id, write: true });
      else ui.editing = last;
    }
  }

  const elsewhere = () => !!document.querySelector("dialog[open]") || (document.activeElement !== input && document.activeElement?.matches("input, textarea"));

  function onpaste(e: ClipboardEvent) {
    if (!e.clipboardData || elsewhere()) return;
    const files = pastedFiles(e.clipboardData);
    if (files.length) {
      e.preventDefault();
      void add(files);
    } else if (document.activeElement !== input) {
      const written = e.clipboardData.getData("text/plain");
      // WebKitGTK doesn't always show the text here, but it can paste it.
      if (!written) return input.focus();
      e.preventDefault();
      insert(written);
    }
  }

  function insert(s: string) {
    if (!ui.editing && store.archive) (store.archive = null), flushSync();
    input.focus();
    // execCommand keeps the browser's undo history, which setting the value would erase.
    if (!document.execCommand("insertText", false, s)) input.setRangeText(s, input.selectionStart, input.selectionEnd, "end");
    text = input.value;
  }

  // Typing anywhere starts a note.
  function typeAnywhere(e: KeyboardEvent) {
    if (e.key === "Escape" && picker && !elsewhere()) return (picker = false), input.focus();
    if (e.key.length !== 1 || e.metaKey || e.ctrlKey || e.altKey || elsewhere() || (store.archive && !ui.editing) || recording || adding || ui.menu || ui.selected.size) return;
    if (e.key === " " && document.activeElement?.matches("button, a, audio, video")) return;
    input.focus();
  }

  /** Text that is moved inside of a text field. The browser does that by itself. */
  let moving = false;
  const carriesFiles = (e: DragEvent) => !!e.dataTransfer?.types.some((t) => t === "Files" || t === "text/plain" || t === "text/uri-list");
  function ondragover(e: DragEvent) {
    if (moving || !carriesFiles(e) || document.querySelector("dialog[open]")) return;
    e.preventDefault();
    e.dataTransfer!.dropEffect = "copy";
    dragging = true;
  }
  function ondrop(e: DragEvent) {
    dragging = false;
    if (moving || !e.dataTransfer || document.querySelector("dialog[open]")) return;
    e.preventDefault();
    const folders = [...e.dataTransfer.items].filter((i) => i.webkitGetAsEntry?.()?.isDirectory).length;
    const names = [...e.dataTransfer.items].filter((i) => i.kind === "file").map((i) => !i.webkitGetAsEntry?.()?.isDirectory);
    const files = [...e.dataTransfer.files].filter((_, i) => names[i] !== false);
    if (folders) ui.say("Folders can't be saved. Compress it into a ZIP file first.");
    if (files.length) void add(files);
    else if (!folders) insert(e.dataTransfer.getData("text/plain"));
  }

  onMount(() => {
    if (!isTouch) input.focus();
    void onNativeFiles(add, (over) => (dragging = over), insert);
    void goOn().then(sharedContent).then((s) => {
      if (!s) return;
      if (s.text && ui.editing) localStorage.setItem("draft", (draft = join(draft, s.text)));
      else if (s.text) text = join(text, s.text);
      void add(s.files);
    });
    return () => (ui.editing = null); // signed out
  });

  /** On macOS the notes go on under it, and shell.css has to know how much of them it covers. */
  function measure(footer: HTMLElement) {
    const size = new ResizeObserver(() => document.documentElement.style.setProperty("--foot", `${footer.offsetHeight}px`));
    size.observe(footer);
    return () => size.disconnect();
  }

  // The picker and its emoji list are only downloaded when first used.
  const emoji = (host: HTMLElement) => {
    void Promise.all([import("emoji-picker-element"), import("emoji-picker-element-data/en/emojibase/data.json?url")]).then(
      ([{ Picker }, { default: dataSource }]) => {
        const el = new Picker({ dataSource });
        el.addEventListener("emoji-click", (e) => insert(e.detail.unicode ?? ""));
        host.replaceChildren(el);
      },
    );
  };
</script>

<svelte:window {onpaste} onkeydown={typeAnywhere} />
<svelte:document ondragstart={(e) => (moving = !!(e.target as Element).matches?.("input, textarea"))} ondragend={() => (moving = false)} {ondragover} {ondrop} ondragleave={(e) => !e.relatedTarget && (dragging = false)} />

{#if dragging}<div class="drop" out:fade><p>Drop to save</p></div>{/if}

<footer {@attach measure}>
  <div class="column">
    {#if ui.editing}
      <div class="editing" transition:grow>
        <Icon name="edit" size={20} />
        <span>Editing: {ui.editing.body.slice(0, 120)}</span>
        <button class="icon-button" aria-label="Cancel editing" onclick={() => (ui.editing = null)}><Icon name="close" size={20} /></button>
      </div>
    {/if}
    {#if staged.length || preparing}
      <div class="staged" transition:grow>
        <ul>
          {#each staged as s (s.p.info.id)}
            {const { p, url } = $derived(s)}
            {const file = $derived(isFile(s))}
            <li title={file ? s.source.name : p.info.name} animate:shift out:fade>
              {#if url && !file}
                <img src={url} alt="" style:background-image={blur(p.info.thumbhash) && `url(${blur(p.info.thumbhash)})`} />
                {#if p.kind === "photo"}<button class="change" disabled={redone.includes(s)} aria-label="Edit {p.info.name}" title="Crop, rotate, draw or write on it" onclick={() => (changing = s)}><span><Icon name="edit" size={14} /></span></button>{/if}
                {#if p.kind === "video" && p.shapes!.length > (p.shapes![0]?.native ? 1 : 0)}
                  {const size = $derived(shapeOf(s)?.short)}
                  <button class="change" aria-label="Quality of {p.info.name}" title="Choose the quality" onclick={() => (sizing = { ...s })}><span class="size-of"><Icon name="settings" size={14} />{size ? `${size}p` : "Original"}</span></button>
                {/if}
              {:else}<span class="name">{file ? s.source.name : p.info.name}</span><span class="size">{p.info.duration && !file ? formatDuration(p.info.duration) : formatSize(file ? s.source.size : p.info.size)}</span>{/if}
              <button aria-label="Remove {p.info.name}" onclick={() => unstage(p.info.id)}><Icon name="close" size={14} /></button>
            </li>
          {/each}
          {#if preparing}<li class="wait">Reading…</li>{/if}
        </ul>
        {#if seen.length}
          <label class="compress" transition:grow><input class="tick" type="checkbox" bind:checked={compress} />Compress {what}<span>{compress ? (before === after ? "" : `${videos.length ? "about " : ""}${after} instead of ${before}`) : `Sent as files, ${before}`}</span></label>
        {/if}
      </div>
    {/if}
    <div class={["row", { recording }]}>
      <button class={["icon-button", "add", { adding }]} aria-label="Add" aria-haspopup="menu" aria-expanded={!!adding} onclick={(e) => { const r = e.currentTarget.getBoundingClientRect(); adding = { x: r.left, y: r.top - 6 }; }}><Icon name="plus" /></button>
      {#key adding}{#if adding}<Popup {...adding} up close={() => (adding = null)} items={[["file", "Files", () => chooser.click()], ["checklist", "Checklist", () => ui.openList({})], ["snippet", "Snippet", () => ui.openSnippet({})], ["poll", "Poll", poll], ["pin", "Location", () => (ui.locating = true)]]} />{/if}{/key}
      <input bind:this={chooser} type="file" multiple hidden onchange={() => (add([...chooser.files!]), (chooser.value = ""))} />
      <textarea bind:this={input} bind:value={text} rows="1" placeholder={staged.length ? "Add a caption" : "Write a note"} aria-label="Note" enterkeyhint={isTouch ? "enter" : "send"} {onkeydown} onbeforeinput={(e) => recording && e.preventDefault()}></textarea>
      {#if isLong(text) && !ui.editing && !staged.length && !preparing}<button class="icon-button" in:fade aria-label="Open as a snippet" title="Open as a snippet, with more space and a title" onclick={expand}><Icon name="expand" size={20} /></button>{/if}
      {#if !isTouch}
        <button class="icon-button" aria-label="Emoji" aria-expanded={picker} onclick={() => (picker = !picker)}><Icon name="emoji" /></button>
        {#if picker}<div class="picker" out:fade {@attach emoji}></div>{/if}
      {/if}
      {#if recording || !(ready || preparing || text.trim() || ui.editing)}
        <Memo bind:recording keep={(p) => (staged = [...staged, { p, url: "", original: p.file, source: p.file, clear: false, quality: "original" }])} />
      {:else}
      <!-- mousedown would move the focus and close the phone's keyboard -->
      <button class="send" aria-label={ui.editing ? "Save changes" : "Save"} disabled={ui.editing ? !text.trim() && !ui.editing.files.length : !ready} onmousedown={(e) => e.preventDefault()} onclick={submit}>
        <Icon name={ui.editing ? "check" : "send"} />
      </button>
      {/if}
    </div>
  </div>
</footer>

<!-- With a new key it can be opened again while it fades out. -->
{#key sizing}{#if sizing}
  {const s = $derived(sizing)}
  {#await import("./Quality.svelte") then { default: Quality }}
    <Quality p={s.p} url={s.url} file={s.source} shape={shapeOf(s) || undefined} done={(to) => resize(s, to?.short)} close={() => (sizing = null)} />
  {/await}
{/if}{/key}

{#if changing}
  {const s = $derived(changing)}
  {#await import("./Editor.svelte") then { default: Editor }}
    {#await import("../lib/edit") then { NONE }}
      <Editor file={s.original} edits={s.edits ?? NONE} clear={s.clear} done={(result) => changed(s, result)} close={() => (changing = null)} />
    {/await}
  {/await}
{/if}

<style>
  footer { flex: none; background: var(--bar); padding-bottom: env(safe-area-inset-bottom); position: relative; }
  :global(.keyboard) footer { padding-bottom: 0; }
  .column { max-width: 760px; margin: 0 auto; }
  .row { display: flex; align-items: flex-end; padding: 5px 6px; position: relative; }
  /* The text field stays there and focused. Otherwise the phone's keyboard would close and move the microphone from under the finger. */
  .recording > textarea { opacity: 0; }
  .recording > :is(.icon-button, .picker) { visibility: hidden; }
  textarea { flex: 1; min-width: 0; min-height: 44px; max-height: min(40vh, 320px); padding: 11px 4px; border: 0; outline: 0; background: none; resize: none; field-sizing: content; line-height: 22px; }
  textarea::placeholder { color: var(--quiet); }
  .add :global(svg) { transition: rotate 0.15s; }
  .adding :global(svg) { rotate: 45deg; }
  .send { animation: pop 0.15s ease-out; flex: none; width: 44px; height: 44px; display: grid; place-items: center; border-radius: 50%; background: var(--marigold); color: var(--on-marigold); transition: background-color 0.12s, scale 0.12s; }
  .send:active:enabled { scale: 0.9; }
  .send:disabled { background: none; color: var(--quiet); cursor: default; }
  .editing { display: flex; align-items: center; gap: 10px; padding: 4px 6px 0 17px; color: var(--link); font-size: 15px; }
  .editing span { flex: 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  ul { display: flex; gap: 8px; margin: 0; padding: 10px 12px 2px; list-style: none; overflow-x: auto; }
  li { position: relative; flex: none; width: 84px; height: 84px; padding: 8px; border-radius: 10px; background: var(--field); font-size: 12px; line-height: 1.25; overflow: hidden; display: flex; flex-direction: column; justify-content: flex-end; animation: pop 0.15s ease-out; }
  li img { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; background-size: cover; }
  li .name { overflow: hidden; overflow-wrap: anywhere; max-height: 3.75em; }
  li .size, .wait { color: var(--quiet); }
  li .change { inset: 0; width: auto; height: auto; border-radius: 10px; background: none; }
  .change span { position: absolute; left: 4px; bottom: 4px; width: 24px; height: 24px; display: grid; place-items: center; border-radius: 50%; background: rgb(28 35 38 / 0.7); }
  .change .size-of { display: flex; align-items: center; gap: 3px; width: auto; padding: 0 8px 0 6px; border-radius: 12px; font-size: 12px; font-weight: 600; }
  .change:focus-visible { outline-offset: -3px; }
  .compress { display: flex; align-items: center; gap: 9px; width: fit-content; max-width: 100%; min-height: 36px; padding: 0 14px; font-size: 14px; cursor: pointer; }
  .compress span { color: var(--quiet); }
  li button { position: absolute; top: 4px; right: 4px; width: 24px; height: 24px; display: grid; place-items: center; border-radius: 50%; background: rgb(28 35 38 / 0.7); color: #fff; }
  .picker { position: absolute; right: 8px; bottom: calc(100% + 8px); z-index: 5; border-radius: 12px; overflow: hidden; box-shadow: 0 4px 24px rgb(0 0 0 / 0.25); min-height: 400px; min-width: 340px; background: var(--bar); transform-origin: bottom right; animation: pop 0.12s ease-out; }
  .picker :global(emoji-picker) { --background: var(--bar); --border-color: var(--line); --border-size: 0; --input-font-color: var(--ink); --indicator-color: var(--marigold); --outline-color: var(--link); height: 400px; }
  .drop { position: fixed; inset: 0; z-index: 20; display: grid; place-items: center; background: color-mix(in srgb, var(--marigold) 88%, transparent); color: var(--on-marigold); pointer-events: none; animation: appear 0.12s; }
  .drop p { font-size: 28px; font-weight: 650; }
</style>
