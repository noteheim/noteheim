<script lang="ts">
  import { formatSize, isVisual } from "../lib/media";
  import { canOpen, open, openLink, save } from "../lib/platform";
  import { isLive } from "../lib/geo";
  import { current, isHere, look, stopLive, whileSeen } from "../lib/live.svelte";
  import { formatList, parseList } from "../lib/list";
  import { ownPoll } from "../lib/ownpoll";
  import { parsePoll } from "../lib/poll";
  import { formatSnippet, parseSnippet } from "../lib/snippet";
  import { speech } from "../lib/speech.svelte";
  import { store } from "../lib/store.svelte";
  import { addWaveform, editList, retry } from "../lib/sync";
  import { isBigEmoji, onlyLink, split } from "../lib/text";
  import type { FileInfo, Message } from "../lib/types";
  import { ui } from "../lib/ui.svelte";
  import { isAudio, isMemo } from "../lib/wave";
  import Audio from "./Audio.svelte";
  import Card from "./Card.svelte";
  import Checks from "./Checks.svelte";
  import Icon from "./Icon.svelte";
  import Picture from "./Picture.svelte";
  import Place from "./Place.svelte";
  import Poll from "./Poll.svelte";
  import Rich from "./Rich.svelte";

  /** `search` is set on the match that the search is showing. */
  let { message: m, search = "" }: { message: Message; search?: string } = $props();

  const visuals = $derived(m.files.filter(isVisual));
  const others = $derived(m.files.filter((f) => !isVisual(f)));
  const FOLD = 280;
  /** Transcripts can be very long. Unless the search has found something in it. */
  let unfolded = $state(false);
  const folded = $derived(!unfolded && !search && m.body.length > FOLD * 1.5 && others.some(isAudio));
  const working = $derived(speech.working[m.id]);
  const shown = $derived(folded ? `${m.body.slice(0, FOLD).replace(/\s+\S*$/, "")}… ` : m.body);
  const snippet = $derived(m.files.length ? null : parseSnippet(m.body));
  const list = $derived(m.files.length ? null : parseList(m.body));
  const asked = $derived(m.files.length ? null : parsePoll(m.body));
  const poll = $derived(asked && ownPoll(m.id, asked));
  let onScreen = $state(false);
  function notice(el: Element) {
    const screen = new IntersectionObserver((e) => (onScreen = e.at(-1)!.isIntersecting));
    screen.observe(el);
    return () => screen.disconnect();
  }
  $effect(() => {
    void store.connection;
    if (poll && onScreen && !store.pending(m.id)) poll.seen();
  });
  const check = (i: number) => editList(m.id, m.body, formatList({ ...list!, rows: list!.rows.with(i, { ...list!.rows[i], done: !list!.rows[i].done }) }));
  const link = $derived(m.preview?.title ? onlyLink(m.body) : null);
  const big = $derived(!m.files.length && isBigEmoji(m.body));
  const place = $derived(m.files.length ? null : current(m));
  /** Shared by another device, which sends it only while somebody looks. */
  const looking = $derived(!store.local && store.online && isLive(place) && !isHere(m.id));
  const watch = (el: Element) => whileSeen(el, () => look(m.id));
  const op = $derived(store.pending(m.id));
  /** A sound with nothing under it has the time of the note on its own last line. */
  const ending = $derived(m.body || m.remind_at || m.edited_at || working !== undefined ? undefined : others.slice(-1).find((f) => isAudio(f) && !store.removed.has(f.id)));
  const selecting = $derived(ui.selected.size > 0);
  /** The note that the menu or the editing is about. */
  const active = $derived(ui.menu?.message.id === m.id || ui.editing?.id === m.id || ui.list?.id === m.id || ui.snippet?.id === m.id);
  /** Just written, here or on another device. The history doesn't move. */
  // svelte-ignore state_referenced_locally
  const fresh = Math.abs(Date.now() - m.created_at) < 2000;
  const time = $derived(new Date(m.created_at).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }));

  function reminder(at: number) {
    const today = new Date(at).toDateString() === new Date().toDateString();
    return new Date(at).toLocaleString([], { ...(!today && { day: "numeric", month: "short" }), hour: "numeric", minute: "2-digit" });
  }

  function menu(e: { clientX: number; clientY: number; target: EventTarget | null }) {
    const id = (e.target as Element).closest?.<HTMLElement>("[data-file]")?.dataset.file;
    ui.menu = { message: m, file: m.files.find((f) => f.id === id), x: e.clientX, y: e.clientY };
  }

  // iOS has no contextmenu event for a long press.
  let hold = 0;
  let held = false;
  function touchstart(e: TouchEvent) {
    held = false;
    if (e.touches.length > 1 || selecting) return;
    const { clientX, clientY, target } = e.touches[0];
    hold = window.setTimeout(() => {
      held = true;
      menu({ clientX, clientY, target });
    }, 420);
  }
  const cancel = () => clearTimeout(hold);

  // Browsers on a Mac select the word under a right click, so only text selected before the click counts.
  let selection = "";

  function clickCapture(e: MouseEvent) {
    if (!selecting && !held) return;
    e.preventDefault();
    e.stopPropagation();
    if (held) held = false;
    else ui.toggle(m.id);
  }

  /** Upload progress, then the file's extension. */
  function badge(f: FileInfo) {
    const part = store.progress[f.id] ?? 1;
    return part < 1 ? `${Math.floor(part * 100)}%` : f.name.split(".").at(-1)!.slice(0, 4).toLowerCase();
  }

  function openFile(f: FileInfo) {
    if (store.progress[f.id] === undefined && !op && !store.removed.has(f.id)) void open(f);
  }
</script>

{#snippet marked(text: string)}{#each split(text, search) as piece, i}{#if i % 2}<mark>{piece}</mark>{:else}{piece}{/if}{/each}{/snippet}
{#snippet stamp()}<span class="stamp">
        {#if m.remind_at}<span class="reminder" title="Reminder"><Icon name="bell" size={14} />{reminder(m.remind_at)}</span>{/if}{#if m.edited_at}<span>edited</span>{/if}<time datetime={new Date(m.created_at).toISOString()}>{time}</time>{#if op?.error}<span class="failed" title={op.error}><Icon name="alert" size={14} /></span>{:else if op}<span class="late" title="Waiting to be saved"><Icon name="clock" size={14} /></span>{:else}<span title="Saved"><Icon name="check" size={14} /></span>{/if}
      </span>{/snippet}

<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
<article
  id="m-{m.id}"
  class={{ selected: ui.selected.has(m.id), flash: ui.highlight === m.id, selecting, active, fresh }}
  onclickcapture={clickCapture}
  onpointerdown={() => (selection = String(getSelection()))}
  oncontextmenu={(e) => {
    // Keep the browser's own menu for selected text and links, except a preview, which fills the whole note.
    if ((e.target as Element).closest("a[href]:not(.preview)") || selection) return;
    e.preventDefault();
    getSelection()?.removeAllRanges();
    cancel();
    if (!selecting) menu(e);
  }}
  ontouchstart={touchstart}
  ontouchmove={cancel}
  ontouchend={(e) => { cancel(); if (held) e.preventDefault(); }}
  ontouchcancel={cancel}
>
  <button class="more" aria-label="Message options" onclick={(e) => { const r = e.currentTarget.getBoundingClientRect(); menu({ clientX: r.left, clientY: r.bottom, target: e.currentTarget }); }}>
    <Icon name="more" size={20} />
  </button>
  <div class={["bubble", { big, place, list: list || snippet, asked, media: visuals.length, many: visuals.length > 1, bare: visuals.length && !m.body && !others.length }]}>
    {#if visuals.length}
      <div class={["album", { single: visuals.length === 1 }]}>
        {#each visuals as f, i (f.id)}
          <Picture file={f} crop={visuals.length > 1} wide={i === 0 && visuals.length % 2 === 1} onopen={() => (ui.viewing = f)} />
        {/each}
      </div>
    {/if}
    {#each others as f (f.id)}
      {const gone = $derived(store.removed.has(f.id))}
      {#if isAudio(f) && !gone}
        <div class="file" data-file={f.id}>
          <Audio file={f} here={!!op} onfirst={() => addWaveform(m.id, f)} note={(store.progress[f.id] ?? 1) < 1 ? badge(f) : isMemo(f) ? "" : formatSize(f.size)} end={f === ending ? stamp : undefined}>
            {#if !isMemo(f)}<span class="name">{@render marked(f.name)}</span>{/if}
          </Audio>
        </div>
      {:else}
      <div class="file" data-file={f.id}>
        <button class="open" onclick={() => openFile(f)} title={canOpen(f) ? "Open" : "Save"}>
          <span class="badge">{badge(f)}</span>
          <span class="meta"><span class="name">{@render marked(f.name)}</span><span class="size">{gone ? "Removed to make space" : formatSize(f.size)}</span></span>
        </button>
        {#if !op && !gone}<button class="icon-button" aria-label="Save {f.name}" onclick={() => save(f)}><Icon name="download" size={20} /></button>{/if}
      </div>
      {/if}
    {/each}
    {#if place}<div class="card" {@attach looking && watch}><Place {place} waiting={looking} stop={() => stopLive(m.id, m.body)} /></div>{/if}
    {#if poll}
      <div {@attach notice}><Poll {poll} owner votes={!store.local} {search} pruning={ui.pruning === m.id} end={stamp} /></div>
    {:else if list}
      <Checks {list} {search} limit={search ? Infinity : 10} tick={check} more={() => ui.openList({ id: m.id })} />
      <div class="last"><button class="add" onclick={() => ui.openList({ id: m.id, add: true })}><Icon name="plus" size={18} />Add item</button>{@render stamp()}</div>
    {:else if snippet}
      <Card {snippet} {search} open={() => ui.openSnippet({ id: m.id })} change={(text) => editList(m.id, m.body, formatSnippet({ ...snippet, text }))} />
      <div class="last"><button class="unfold" onclick={() => ui.openSnippet({ id: m.id })}>Open</button>{@render stamp()}</div>
    {:else if !ending}<div class="text">
      {#if place}<!-- the card says it -->{:else if link}<a class="preview" href={link} title={link} target="_blank" rel="noopener noreferrer" onclick={(e) => openLink(e, link)}><strong>{@render marked(m.preview!.title)}</strong>{#if m.preview!.description}<span class="description">{@render marked(m.preview!.description)}</span>{/if}<span class="site">{new URL(link).hostname.replace(/^www\./, "")}</span></a>{:else}<Rich text={shown} {search} />{#if folded}<button class="unfold" onclick={() => (unfolded = true)}>Show all</button>{:else if working !== undefined && !m.body}<span class="working">Transcribing…{working > 0 ? ` ${Math.floor(working * 100)}%` : ""}</span>{/if}{/if}{@render stamp()}</div>{/if}
    {#if op?.error}
      <div class="problem" role="alert">{op.error}
        {#if op.need}<button onclick={() => (ui.full = true)}>Make space</button>
        {:else}<button onclick={() => retry(m.id)}>Try again</button>{#if op.big}&ensp;<button onclick={() => (ui.plans = "")}>See plans</button>{/if}{/if}</div>
    {/if}
  </div>
</article>

<style>
  article { display: flex; justify-content: flex-end; align-items: center; gap: 2px; padding: 2px 12px; transition: background-color 0.12s; }
  .fresh .bubble { animation: rise 0.2s cubic-bezier(0.2, 0.9, 0.3, 1); }
  .bubble { position: relative; max-width: min(480px, 86%); min-width: 0; padding: 7px 11px; border-radius: 14px 14px 4px 14px; background: var(--note); overflow-wrap: anywhere; }
  .text { white-space: pre-wrap; }
  .unfold { color: var(--link); font-weight: 600; }
  .working { font-size: 15px; color: var(--quiet-on-note); }
  /* The site stays inline, so the time fits next to it. */
  .preview { color: inherit; text-decoration: none; }
  .preview strong, .description { display: -webkit-box; -webkit-box-orient: vertical; overflow: hidden; }
  .preview strong { -webkit-line-clamp: 2; line-clamp: 2; font-weight: 600; color: var(--link); }
  .preview:hover strong { text-decoration: underline; }
  .description { -webkit-line-clamp: 3; line-clamp: 3; margin-top: 2px; font-size: 15px; }
  .site { font-size: 13px; color: var(--quiet-on-note); }
  .media { overflow: hidden; }
  /* The picture decides the width and the caption wraps under it. */
  .media .text { width: 0; min-width: 100%; }
  .many { width: min(400px, 86%); }
  .media:not(.bare) .album { margin: -7px -11px 7px; width: calc(100% + 22px); max-width: none; }
  .place { width: min(320px, 86%); overflow: hidden; }
  .card :global(.map) { margin: -7px -11px 8px; }
  .list { min-width: min(260px, 86%); }
  .asked { width: min(360px, 86%); }
  .last { display: flex; align-items: flex-end; justify-content: space-between; }
  .add { display: flex; align-items: center; gap: 11px; min-height: 32px; color: var(--quiet-on-note); }
  .last .unfold { min-height: 32px; padding-right: 20px; }
  .add:hover { color: var(--ink); }
  .stamp { float: right; display: inline-flex; align-items: center; gap: 4px; margin: 7px -3px -3px 12px; font-size: 12px; line-height: 16px; color: var(--quiet-on-note); white-space: nowrap; user-select: none; }
  .stamp > span { display: inline-flex; }
  .reminder { gap: 2px; margin-right: 4px; }
  .file ~ .text > .stamp:only-child, .place .stamp { margin-top: 0; }
  .file .stamp { margin: 0 -3px 0 auto; }
  .big { background: none; }
  .big .text { font-size: 48px; line-height: 1.15; text-align: right; }
  .big .stamp, .bare .stamp { padding: 1px 7px; border-radius: 10px; background: rgb(28 35 38 / 0.62); color: #fff; }
  .big .stamp { float: none; display: flex; width: fit-content; margin: 2px 0 0 auto; }
  .bare { padding: 0; background: none; }
  .bare .text { width: auto; min-width: 0; position: absolute; right: 8px; bottom: 7px; margin: 0; pointer-events: none; }
  .bare .stamp { margin: 0; }
  .album { display: grid; grid-template-columns: 1fr 1fr; gap: 2px; overflow: hidden; }
  .album.single { display: block; width: auto; }
  .bare .album { border-radius: 14px 14px 4px 14px; }
  .file { display: flex; align-items: center; width: 300px; min-width: 100%; max-width: 100%; }
  .file .open { flex: 1; min-width: 0; display: flex; align-items: center; gap: 10px; padding: 4px 0; text-align: left; }
  .badge { flex: none; width: 46px; height: 46px; display: grid; place-items: center; border-radius: 10px; background: var(--marigold); color: var(--on-marigold); font-size: 13px; font-weight: 650; }
  .meta { min-width: 0; display: grid; }
  .name { font-weight: 550; overflow: hidden; text-overflow: ellipsis; display: -webkit-box; -webkit-line-clamp: 2; line-clamp: 2; -webkit-box-orient: vertical; }
  .size { font-size: 13px; color: var(--quiet-on-note); }
  .failed { color: var(--danger); }
  .problem { clear: both; padding-top: 6px; font-size: 14px; color: var(--danger); }
  .problem button { text-decoration: underline; font-weight: 600; }
  .more { width: 32px; height: 32px; display: grid; place-items: center; border-radius: 50%; color: var(--quiet); opacity: 0; transition: opacity 0.1s; }
  .more:focus-visible, .active .more { opacity: 1; }
  .selecting { cursor: pointer; user-select: none; }
  .active { background: color-mix(in srgb, var(--marigold) 14%, transparent); }
  .selected { background: color-mix(in srgb, var(--marigold) 26%, transparent); }
  .flash { animation: flash 1.6s ease-out; }
  @keyframes flash { from { background: color-mix(in srgb, var(--marigold) 45%, transparent); } }
  @media (hover: hover) { article:hover .more { opacity: 1; } }
  @media (pointer: coarse) {
    .more { display: none; }
    .add, .last .unfold { min-height: 40px; }
    article { -webkit-touch-callout: none; user-select: none; -webkit-user-select: none; }
  }
</style>
