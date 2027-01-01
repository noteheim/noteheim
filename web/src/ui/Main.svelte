<script lang="ts">
  import { onMount, tick, untrack } from "svelte";
  import { isVisual } from "../lib/media";
  import { getMessage } from "../lib/db";
  import { isSnippet, parseSnippet, unmarked } from "../lib/snippet";
  import { copy, gtk, installUpdate, isTouch, onHeader, onReminder, setHeader } from "../lib/platform";
  import { parsePlace, readable } from "../lib/geo";
  import { parsePoll } from "../lib/poll";
  import { store } from "../lib/store.svelte";
  import { archive, remove } from "../lib/outbox";
  import { clock, excerpt, fold, matcher } from "../lib/text";
  import type { Message } from "../lib/types";
  import { fade, grow, move, ui } from "../lib/ui.svelte";
  import Bubble from "./Bubble.svelte";
  import Composer from "./Composer.svelte";
  import Icon from "./Icon.svelte";
  import Menu from "./Menu.svelte";

  let { signedOut }: { signedOut: () => void } = $props();

  /** Loaded right after the first drawing, and again by the next tap when that failed. */
  let dialogs = $state.raw<typeof import("./dialogs")>();
  $effect(() => {
    void [ui.reminding, ui.poll, ui.list];
    if (!dialogs) void import("./dialogs").then((m) => (dialogs = m), () => {});
  });

  let scroller: HTMLElement;
  let top: HTMLElement;
  let bottom: HTMLElement;
  let away = $state(false);
  /** There are notes above, under the header. */
  let under = $state(false);
  /** Something new has come from another device, further down. */
  let unseen = $state(false);
  let searching = $state(false);
  let query = $state("");
  let results = $state.raw<Message[] | null>(null);
  /** The match being shown, 0 is the newest. */
  let at = $state(0);
  /** The list of matches is open. */
  let listing = $state(false);
  /** Only snippets, also all of them. There is a button for it when there are any. */
  let only = $state(false);
  let any = $state(false);
  /** Something is in the archive, so there is a button that opens it. */
  let stashed = $state(false);
  let input = $state<HTMLInputElement>();
  let panel = $state<HTMLElement>();
  let list = $state<HTMLElement>();
  /** How many matches are in the list. More of them follow when it's scrolled. */
  let rows = $state(100);

  /** Notes that are drawn at once, and added when the end of them comes near. */
  const PART = 100;
  /** The times of the first and last note that is drawn. No browser can lay out 100,000 notes, so a jump far back draws only what is around it. */
  let from = $state(-Infinity);
  let to = $state(Infinity);
  /** The archive is open, and not the chat. */
  const archived = $derived(!!store.archive);
  const drawn = $derived(from === -Infinity && to === Infinity ? store.visible : store.visible.filter((m) => m.created_at >= from && m.created_at <= to));
  // So many come at once only when this device has just got an account and all its notes wait to be sent.
  let count = 0;
  let was = false;
  $effect.pre(() => {
    if (archived === was) return;
    was = archived;
    untrack(() => {
      ui.selected = new Set();
      last = undefined;
      unseen = false;
      from = store.visible.at(-PART)?.created_at ?? -Infinity;
      to = Infinity;
      move(scroller, { opacity: [0, 1] }, 200);
      void tick().then(() => toBottom()).then(look);
    });
  });
  $effect.pre(() => {
    const { length } = store.visible;
    if (length > count + 10 * PART && untrack(() => from) === -Infinity) from = store.visible.at(-PART)!.created_at;
    count = length;
  });

  const days = $derived.by(() => {
    const groups: { key: string; day: string; at: number; messages: Message[] }[] = [];
    for (const m of drawn) {
      const day = new Date(m.created_at).toDateString();
      // A day can come twice: unsent notes are last, also when another device has written something since.
      if (groups.at(-1)?.day !== day) groups.push({ key: groups.some((g) => g.day === day) ? `${day} ${m.id}` : day, day, at: m.created_at, messages: [] });
      groups.at(-1)!.messages.push(m);
    }
    return groups;
  });

  const midnight = () => new Date().setHours(0, 0, 0, 0);
  let today = $state(midnight());
  onMount(() => {
    const timer = setInterval(() => (today = midnight()), 10_000);
    return () => clearInterval(timer);
  });
  function label(at: number) {
    const d = new Date(at);
    const days = Math.round((today - new Date(at).setHours(0, 0, 0, 0)) / 864e5);
    if (days === 0) return "Today";
    if (days === 1) return "Yesterday";
    const year = d.getFullYear() === new Date(today).getFullYear() ? undefined : ("numeric" as const);
    return d.toLocaleDateString([], { day: "numeric", month: "long", year });
  }

  // The list is laid out from the bottom (column-reverse), so it opens at the newest message without scrolling.
  async function toBottom(smooth = false) {
    jumps++;
    const far = to !== Infinity;
    if (far) await forgetOlder();
    scroller.scrollTo({ top: 0, behavior: smooth && !far ? "smooth" : "instant" });
  }
  /** Draws only the newest ones again. */
  async function forgetOlder() {
    store.forgetOlder();
    from = store.visible.at(-PART)?.created_at ?? -Infinity;
    to = Infinity;
    await tick();
    look();
  }
  let resting = 0;
  function onscroll() {
    away = scroller.scrollTop < -300;
    if (!away && to === Infinity) unseen = false;
    passPins();
    clearTimeout(resting);
    // What somebody has scrolled past stays in the memory only until they are back for a moment.
    if (!away && to === Infinity && drawn.length > 3 * PART) resting = window.setTimeout(() => !searching && scroller && to === Infinity && void forgetOlder(), 1000);
  }

  /** Changes what is below without moving what somebody is reading. */
  async function hold(change = () => {}) {
    const reading = document.elementsFromPoint(scroller.clientWidth / 2, scroller.getBoundingClientRect().top + 80).find((e) => e.matches("article, section"));
    const before = reading?.getBoundingClientRect().top;
    change();
    await tick();
    if (!reading?.isConnected) return;
    const moved = reading.getBoundingClientRect().top - before!;
    scroller.scrollTop += moved;
    scrolled += moved;
  }

  const heights = () => [...scroller.querySelectorAll<HTMLElement>("article, h2")].map((el) => [el, el.getBoundingClientRect()] as const);
  /** Call it before the notes change, and what it returns right after: they glide to their new places, and deleted ones fade where they were. */
  function glide(own = false) {
    const before = new Map(heights());
    const room = scroller.getBoundingClientRect();
    const seen = (r?: DOMRect) => !!r && r.bottom > room.top && r.top < room.bottom;
    const jump = jumps;
    // What comes in while somebody was far away has nothing to do with what was on the screen.
    const near = !own || (scroller.scrollTop > -room.height && to === Infinity);
    return () => {
      if (!near || !scroller || (jump !== jumps && !own)) return;
      for (const a of gliding) a?.cancel();
      gliding = [];
      let by = 0;
      for (const [el, now] of heights()) {
        const was = before.get(el);
        // A new one comes together with the one above it.
        if (was) by = was.top - now.top;
        if (Math.abs(by) > 1 && Math.abs(by) < room.height && (seen(was) || seen(now))) gliding.push(move(el, [{ transform: `translateY(${by}px)` }, { transform: "none" }], 220));
      }
      if (own) return;
      const here = new Set(store.visible.map((m) => `m-${m.id}`));
      for (const [el, r] of before) if (!el.isConnected && !here.has(el.id) && seen(r)) vanish(el, r, room);
    };
  }
  let gliding: (Animation | undefined)[] = [];
  function vanish(el: HTMLElement, r: DOMRect, room: DOMRect) {
    el.removeAttribute("id");
    el.inert = true;
    el.ariaHidden = "true";
    el.style.cssText = `position: absolute; left: ${r.left - room.left}px; top: ${r.top - room.top}px; width: ${r.width}px; height: ${r.height}px; margin: 0; transform-origin: right`;
    const fading = move(el, [{ opacity: 1 }, { opacity: 0, transform: "scale(0.96)" }], 150);
    if (!fading) return;
    scroller.after(el);
    fading.onfinish = () => el.remove();
  }

  // Your own new message always scrolls into view. One from another device doesn't move what you are reading.
  let lastSent = untrack(() => store.outbox.at(-1)?.n ?? 0);
  let last: Message | undefined;
  $effect.pre(() => {
    const newest = store.visible.at(-1);
    const sent = store.outbox.findLast((o) => o.kind === "create")?.n ?? 0;
    if (!scroller) return;
    const own = sent > lastSent;
    const settle = untrack(() => glide(own));
    if (own) {
      lastSent = sent;
      void tick().then(() => toBottom()).then(settle);
    } else {
      if (last && newest && newest.id !== last.id && newest.created_at > last.created_at && scroller.scrollTop < -300) unseen = true;
      void (scroller.scrollTop > -40 ? tick() : hold()).then(settle);
    }
    last = newest;
  });
  // The text field gets the size of the text that is edited.
  $effect.pre(() => {
    void ui.editing;
    if (scroller) void tick().then(untrack(() => glide()));
  });

  let seen: IntersectionObserver | undefined;
  onMount(() => {
    seen = new IntersectionObserver((e) => e.forEach((x) => x.isIntersecting && void (x.target === top ? older() : newer())), { root: scroller, rootMargin: "1200px" });
    look();
    const edge = new IntersectionObserver((e) => (under = !e.at(-1)!.isIntersecting), { root: scroller });
    edge.observe(top);
    return () => (seen!.disconnect(), edge.disconnect());
  });
  /** The observer only reports changes. If an end is still in view, or is again before the next frame, it has to start over. */
  function look() {
    if (!top) return; // the chat was closed meanwhile
    for (const end of [top, bottom]) {
      seen?.unobserve(end);
      seen?.observe(end);
    }
  }
  // Everything that has come so far may be in the archive.
  $effect(() => void (store.complete && look()));
  async function older() {
    if (from !== -Infinity) {
      const first = store.visible.findIndex((m) => m.created_at >= from);
      from = store.visible[first - PART]?.created_at ?? -Infinity;
    } else if (archived) return;
    else {
      const oldest = store.messages[0];
      await store.loadOlder();
      if (store.messages[0] === oldest) return;
    }
    await tick();
    look();
  }
  async function newer() {
    if (to === Infinity) return;
    await hold(() => {
      const last = store.visible.findLastIndex((m) => m.created_at <= to);
      to = store.visible[last + PART]?.created_at ?? Infinity;
    });
    look();
  }

  /* ---------- Pins ---------- */

  /** The list of pinned notes is open. */
  let pinning = $state(false);
  const several = $derived(store.pinned.length > 1);
  $effect(() => {
    if (!several || searching) pinning = false;
  });
  /** The bar is out of the way while somebody scrolls up, and comes back when they scroll down. */
  let passing = $state(false);
  let scrolled = 0;
  function passPins() {
    const { scrollTop: now, scrollHeight, clientHeight } = scroller;
    if (now > -40) passing = false;
    else if (Math.abs(now - scrolled) < 10) return;
    // Safari bounces back at the oldest note. Nobody has scrolled down then.
    else if (now < scrolled || scrollHeight - clientHeight + now > 1) passing = now < scrolled;
    scrolled = now;
  }
  const newestPin = $derived(store.pinned[0]?.id);
  $effect(() => {
    void newestPin;
    passing = false;
  });
  function showPin(m: Message) {
    pinning = false;
    ui.reveal = m.id;
  }

  /* ---------- Search ---------- */

  /** The matches as they are on this device now: with unsent edits, and without the deleted ones. */
  const found = $derived.by(() => {
    if (!results) return [];
    const here = new Map(store.notes.map((m) => [m.id, m]));
    const oldest = store.messages[0]?.created_at ?? Infinity;
    const gone = new Set(store.outbox.flatMap((o) => (o.kind === "delete" ? o.id : [])));
    return results.flatMap((m) => here.get(m.id) ?? (m.created_at < oldest && !store.gone.has(m.id) && !gone.has(m.id) ? m : []));
  });
  const index = $derived(Math.min(at, found.length - 1));
  const current = $derived<Message | undefined>(found[index]);

  // Already while the first letters are typed.
  $effect(() => {
    if (searching) void store.all(true).then((all) => {
      any = all.some((m) => !m.files.length && isSnippet(m.body));
      stashed = all.some((m) => m.archived_at);
    });
  });
  const shelf = $derived(stashed && !archived && !results);

  let asked = 0;
  let shown = "";
  $effect(() => {
    const q = query.trim();
    const mine = ++asked;
    void store.complete; // searches again when the last of the older notes arrives
    const some = only;
    if (!q && !some) return void (results = null);
    const timer = setTimeout(async () => {
      const all = await store.all(true);
      const fits = q ? matcher(q) : () => true;
      const fitting: Message[] = [];
      for (let i = all.length - 1; i >= 0; i--) {
        if (mine !== asked) return;
        if ((!some || (!all[i].files.length && isSnippet(all[i].body))) && fits(folded(all[i]))) fitting.push(all[i]);
        if (i % 5000 === 0) await new Promise((r) => setTimeout(r)); // so that typing stays smooth
      }
      if (mine !== asked) return;
      const searched = `${some} ${q}`;
      const reading = searched === shown && results ? current?.id : undefined;
      results = fitting;
      shown = searched;
      const same = found.findIndex((m) => m.id === reading);
      if (same >= 0) return void (at = same);
      rows = 100;
      void go(0, false);
    }, 150);
    return () => clearTimeout(timer);
  });

  const text = (m: Message) =>
    [m.preview?.title, m.preview?.description, readable(m.body), ...m.files.map((f) => f.name)].filter(Boolean).join(" ").replace(/\s+/g, " ");
  const texts = new WeakMap<Message, string>();
  function folded(m: Message) {
    const known = texts.get(m) ?? fold(text(m));
    texts.set(m, known);
    return known;
  }
  function shortDate(at: number) {
    const d = new Date(at);
    return d.toDateString() === new Date().toDateString()
      ? clock.format(at)
      : d.toLocaleDateString([], { dateStyle: "short" });
  }

  /** Shows a match in the chat or in the archive. Higher numbers are older. Only typing doesn't `turn` from one to the other. */
  async function go(to: number, turn = true) {
    if (!found[to]) return;
    at = to;
    const m = found[to];
    await tick();
    list?.children[to]?.scrollIntoView({ block: "nearest" });
    if (!m.archived_at === archived) {
      if (!turn) return;
      await show(!!m.archived_at);
      await tick();
    }
    if (!(await reach(m.created_at))) return;
    const el = document.getElementById(`m-${m.id}`);
    if (!el) return;
    // In the middle of what the list of matches leaves free. In a long note, the match itself is what counts.
    // On macOS the bars are over the notes too, see shell.css.
    const { scrollPaddingTop, scrollPaddingBottom } = getComputedStyle(scroller);
    const over = listing && panel ? panel.offsetTop + panel.offsetHeight : parseFloat(scrollPaddingTop) || 0;
    const room = scroller.clientHeight - over - (parseFloat(scrollPaddingBottom) || 0);
    const box = ((el.offsetHeight > room && el.querySelector("mark")) || el).getBoundingClientRect();
    scroller.scrollTop += box.top - (scroller.getBoundingClientRect().top + over) - Math.max(8, (room - box.height) / 2);
    flash(m.id);
  }

  let jumps = 0;
  /** Loads the history back to a moment and draws what is around it. False if another jump started in the meantime. */
  async function reach(time: number) {
    const mine = ++jumps;
    while (mine === jumps && !archived && !store.atStart && store.messages[0]?.created_at >= time) {
      if (from === -Infinity) from = store.messages[0].created_at; // what is loaded now isn't drawn yet
      await store.loadOlder(time);
    }
    if (mine !== jumps) return false;
    const { visible } = store;
    const found = visible.findIndex((m) => m.created_at >= time);
    const at = found < 0 ? visible.length - 1 : found;
    if (visible[at] && !drawn.includes(visible[at])) {
      from = visible[at - PART / 2]?.created_at ?? -Infinity;
      to = visible[at + PART / 2]?.created_at ?? Infinity;
    }
    await tick();
    look();
    return mine === jumps;
  }

  let flashing = 0;
  function flash(id: string) {
    ui.highlight = id;
    clearTimeout(flashing);
    flashing = window.setTimeout(() => (ui.highlight = ""), 1700);
  }

  onMount(() => onReminder((id) => (ui.reveal = id)));
  // Runs again with every change until the note is here. The app may have been opened by a reminder from another device.
  $effect(() => {
    const id = ui.reveal;
    const here = store.notes.find((m) => m.id === id);
    if (id) void untrack(() => reveal(id, here));
  });
  async function reveal(id: string, here?: Message) {
    const stored = here ?? (await getMessage(id));
    const m = here ?? (stored && store.overlay([stored]).find((m) => m.id === id));
    if (!m || m.deleted || ui.reveal !== id) return;
    ui.reveal = "";
    ui.settings = false;
    ui.viewing = null;
    closeSearch();
    if (!m.archived_at === archived) {
      await show(!!m.archived_at);
      await tick();
    }
    if (!(await reach(m.created_at))) return;
    document.getElementById(`m-${id}`)?.scrollIntoView({ block: "center" });
    scrolled = scroller.scrollTop;
    flash(id);
  }

  async function goToDay(value: string) {
    const time = new Date(`${value}T00:00`).getTime();
    if (!value || Number.isNaN(time)) return;
    if (!(await reach(time))) return;
    const m = store.visible.find((m) => m.created_at >= time) ?? store.visible.at(-1);
    if (m) document.getElementById(`m-${m.id}`)?.closest("section")?.scrollIntoView({ block: "start" });
  }

  function pick(i: number) {
    listing = false;
    if (matchMedia("(pointer: coarse)").matches) input?.blur(); // the keyboard would cover the note
    void go(i);
    if (only) ui.openSnippet({ id: found[i].id, body: found[i].body });
  }

  function searchKey(e: KeyboardEvent) {
    if (e.isComposing || !["Enter", "ArrowUp", "ArrowDown"].includes(e.key)) return;
    e.preventDefault();
    if (e.key !== "Enter") {
      // Through the list, where the older ones are lower.
      listing = true;
      void go(index + (e.key === "ArrowDown" ? 1 : -1));
    } else if (listing) pick(index);
    else void go(index + (e.shiftKey ? -1 : 1));
  }

  function openSearch() {
    searching = true;
    input?.select();
  }

  function closeSearch() {
    searching = false;
    query = "";
    only = false;
    results = null;
    store.forgetAll();
    jumps++;
  }

  async function show(archive: boolean) {
    if (archive) await store.openArchive();
    else store.archive = null;
  }
  function archiveSelected() {
    archive([...ui.selected], !archived);
    ui.selected = new Set();
  }

  const selected = $derived(store.visible.filter((m) => ui.selected.has(m.id)));
  // One of them may be deleted on another device.
  $effect(() => {
    if (selected.length < ui.selected.size) ui.selected = new Set(selected.map((m) => m.id));
  });
  /** Files have no text to copy. */
  const chosen = $derived(selected.map((m) => (parsePlace(m.body) || parsePoll(m.body) ? readable(m.body) : m.body)).filter(Boolean).join("\n\n"));
  async function copySelected() {
    await copy(chosen);
    ui.selected = new Set();
    ui.say("Copied");
  }
  async function deleteSelected() {
    const messages = selected;
    const n = messages.length;
    if (!(await ui.ask(`Delete ${n === 1 ? "this message" : `${n} messages`}${store.local ? "" : " on all your devices"}?`, "Delete"))) return;
    for (const m of messages) remove(m.id);
    ui.selected = new Set();
  }

  function onkeydown(e: KeyboardEvent) {
    if (document.querySelector("dialog[open]") || ui.menu) return;
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "f") {
      e.preventDefault();
      openSearch();
    } else if (e.key === "Escape") {
      if (pinning) pinning = false;
      else if (ui.selected.size) ui.selected = new Set();
      else if (searching) closeSearch();
      else if (archived) void show(false);
    }
  }

  const status = $derived(store.online || store.local ? "" : navigator.onLine ? "Connecting…" : "Offline");
  $effect(() => setHeader({ chat: true, status, update: ui.update, updating: ui.updating }));
  $effect(() => () => setHeader({}));
  onHeader((what) => (what === "search" ? openSearch() : what === "settings" ? (ui.settings = true) : installUpdate()));

  // Not when it comes back after a selection was cancelled.
  const focus = (el: HTMLInputElement) => void (query || el.focus());
  const viewing = $derived(!!ui.viewing);
  /** Another one for each time it is opened, but not for each picture. */
  const viewer = $derived(viewing && {});
  const gallery = $derived(ui.viewing ? store.visible.flatMap((m) => (m.id && !store.pending(m.id) ? m.files.filter(isVisual) : [])) : []);
</script>

<svelte:window {onkeydown} onpointerdown={(e) => pinning && !(e.target as Element).closest(".pins, .results") && (pinning = false)} />

{#snippet row(m: Message, title: string, said: string, chosen: boolean, onclick: () => void)}
  <li>
    <button aria-current={chosen} title={text(m).slice(0, 600)} {onclick}>
      <span>{#if title}<b>{title}</b>&ensp;{/if}{said}</span>{#if m.archived_at}<i role="img" aria-label="In the archive" title="In the archive"><Icon name="archive" size={16} /></i>{/if}<time datetime={new Date(m.created_at).toISOString()}>{shortDate(m.created_at)}</time>
    </button>
  </li>
{/snippet}

{#if !gtk || archived || searching || ui.selected.size}
<header data-tauri-drag-region="deep" transition:grow>
  {#if ui.selected.size}
    <div class="column" in:fade>
      <button class="icon-button" aria-label="Cancel selection" onclick={() => (ui.selected = new Set())}><Icon name="close" /></button>
      <h1>{ui.selected.size} selected</h1>
      <div class="tools">
        <button class="icon-button" aria-label="Copy text" disabled={!chosen} onclick={copySelected}><Icon name="copy" /></button>
        <button class="icon-button" aria-label={archived ? "Unarchive" : "Archive"} onclick={archiveSelected}><Icon name={archived ? "unarchive" : "archive"} /></button>
        <button class="icon-button" aria-label="Delete" onclick={deleteSelected}><Icon name="trash" /></button>
      </div>
    </div>
  {:else if searching}
    <div class="column" in:fade>
      <button class="icon-button" aria-label="Close search" onclick={closeSearch}><Icon name="back" /></button>
      <input
        class="field" type="search" enterkeyhint="search" placeholder="Search messages and files"
        bind:this={input} bind:value={query} {@attach focus}
        oninput={() => (listing = true)} onclick={() => (listing = true)} onkeydown={searchKey}
      />
      {#if found.length}
        <div class="tools">
          <button class="icon-button" aria-label="Older match" disabled={index >= found.length - 1} onclick={() => go(index + 1)}><Icon name="older" /></button>
          <span class="count" role="status">{index + 1} of {found.length}{store.complete ? "" : "+"}</span>
          <button class="icon-button" aria-label="Newer match" disabled={index <= 0} onclick={() => go(index - 1)}><Icon name="newer" /></button>
        </div>
      {/if}
      <label class={["icon-button", "calendar", { spare: found.length }]}>
        <Icon name="calendar" />
        <input
          type="date" aria-label="Go to a date" title="Go to a date" onchange={(e) => goToDay(e.currentTarget.value)}
          onclick={(e) => { listing = false; try { e.currentTarget.showPicker(); } catch { /* the browser opens it by itself */ } }}
        />
      </label>
    </div>
  {:else if archived}
    <div class="column" in:fade>
      <button class="icon-button" aria-label="Back to the chat" onclick={() => show(false)}><Icon name="back" /></button>
      <h1>Archive</h1>
      <div class="tools"><button class="icon-button" aria-label="Search" onclick={openSearch}><Icon name="search" /></button></div>
    </div>
  {:else}
    <div class="column" in:fade>
      <h1 class="brand"><img src="/icon.svg" alt="" width="30" height="30" />Noteheim{#if status}<small role="status">{status}</small>{/if}</h1>
      {#if ui.update}<button class={["primary", "update", { busy: ui.updating }]} title="Noteheim {ui.update} is here" onclick={installUpdate} disabled={ui.updating}>{ui.updating ? "Updating…" : "Update"}</button>{/if}
      <div class="tools">
        <button class="icon-button" aria-label="Search" onclick={openSearch}><Icon name="search" /></button>
        <button class="icon-button" aria-label="Settings" onclick={() => (ui.settings = true)}><Icon name="settings" /></button>
      </div>
    </div>
  {/if}
</header>
{/if}

<div class={["stage", { under, pinned: store.pinned.length }]}>
  {#if store.pinned.length && !searching && (pinning || !passing)}
    {const last = $derived(store.pinned[0])}
    <div class="pins" transition:grow>
      <button class="column" title={several ? "Pinned messages" : "Pinned message"} aria-expanded={several ? pinning : undefined} onclick={() => (several ? (pinning = !pinning) : showPin(last))}>
        <Icon name="tack" size={18} /><span>{excerpt(text(last), "")}</span>{#if several}<small>{store.pinned.length}</small><Icon name={pinning ? "older" : "newer"} size={18} />{/if}
      </button>
    </div>
  {/if}
  <div class="scroller" bind:this={scroller} {onscroll}>
    <div class="column list">
      <!-- With the list of matches open, there is room to bring even the oldest note out from under it. -->
      <div bind:this={top} style:height={results && listing ? "45vh" : null}></div>
      {#if !store.visible.length}
        {#if archived}<p class="empty">Nothing is archived. Choose "Archive" in the menu of a message, and it moves from the chat to here.</p>
        {:else if (store.local || store.complete) && store.atStart}<p class="empty">Write something down, or drop a file here.{store.local ? "" : " It shows up on all your devices."}</p>
        {:else}<p class="empty late">Loading your notes…</p>{/if}
      {/if}
      {#each days as day (day.key)}
        <section>
          <h2><span>{label(day.at)}</span></h2>
          {#each day.messages as m (m.id)}<Bubble message={m} search={m.id === current?.id ? query : ""} />{/each}
        </section>
      {/each}
      <div bind:this={bottom}></div>
    </div>
  </div>
  {#if searching && (results ? listing : any || shelf)}
    <div class="column results" bind:this={panel} out:fade onscroll={() => panel!.scrollHeight - panel!.scrollTop < panel!.clientHeight + 600 && rows < found.length && (rows += 100)}>
      {#if any || shelf}<div class="kinds">
        {#if any}<button aria-pressed={only} onclick={() => { only = !only; listing = true; if (!isTouch) input?.focus(); }}><Icon name="snippet" size={18} />Snippets</button>{/if}
        {#if shelf}<button onclick={() => { closeSearch(); void show(true); }}><Icon name="archive" size={18} />Archive</button>{/if}
      </div>{/if}
      {#if found.length}
        <ul aria-label="Matches" bind:this={list}>
          {#each found.slice(0, Math.max(rows, index + 2)) as m, i (m.id)}
            {@render row(m, only ? parseSnippet(m.body)?.title || "Snippet" : "", excerpt(text(only ? { ...m, body: unmarked(parseSnippet(m.body)?.text ?? m.body) } : m), query), i === index, () => pick(i))}
          {/each}
        </ul>
      {/if}
      {#if !results}<!-- nothing to say yet -->
      {:else if !store.complete}
        <p>{found.length ? "Older" : "Nothing found yet, older"} notes are still on their way to this device.</p>
      {:else if !found.length}
        <p>Nothing found</p>
      {/if}
    </div>
  {/if}
  {#if pinning}
    <div class="column results pinlist" out:fade>
      <ul aria-label="Pinned messages">{#each store.pinned as m (m.id)}{@render row(m, "", excerpt(text(m), ""), false, () => showPin(m))}{/each}</ul>
    </div>
  {/if}
  <button class={["icon-button", "jump", { away: away || to !== Infinity, unseen }]} aria-label="Go to the newest message" onclick={() => toBottom(true)}><Icon name="down" /></button>
</div>

<!-- Only hidden, because it has what somebody is writing. In the archive it's there for changes. -->
<div class="composer" hidden={archived && !ui.editing}><Composer signIn={signedOut} /></div>
<!-- Each time with another key, or what is opened next would get a dialog that is still closing. -->
{#key ui.menu}{#if ui.menu}<Menu {...ui.menu} />{/if}{/key}
{#key ui.reminding && {}}{#if dialogs && ui.reminding}<dialogs.Remind message={ui.reminding} />{/if}{/key}
{#key viewer}{#if ui.viewing}{#await import("./Viewer.svelte") then { default: Viewer }}<Viewer files={gallery} />{/await}{/if}{/key}
{#key ui.sharing && {}}{#if ui.sharing}{#await import("./Share.svelte") then { default: Share }}<Share of={ui.sharing} />{/await}{/if}{/key}
{#key ui.locating && {}}{#if ui.locating}{#await import("./Locate.svelte") then { default: Locate }}<Locate />{/await}{/if}{/key}
{#key ui.poll && {}}{#if dialogs && ui.poll}<dialogs.NewPoll />{/if}{/key}
{#key ui.list}{#if dialogs && ui.list}<dialogs.List {...ui.list} />{/if}{/key}
{#key ui.snippet}{#if ui.snippet}{#await import("./Snippet.svelte") then { default: Snippet }}<Snippet {...ui.snippet} />{/await}{/if}{/key}
{#key ui.settings && {}}{#if ui.settings}{#await import("./Settings.svelte") then { default: Settings }}<Settings {signedOut} />{/await}{/if}{/key}
{#key ui.full && {}}{#if ui.full}{#await import("./Full.svelte") then { default: Full }}<Full />{/await}{/if}{/key}
{#key ui.plans !== null && {}}{#if ui.plans !== null}{#await import("./Plans.svelte") then { default: Plans }}<Plans />{/await}{/if}{/key}

<style>
  .composer:not([hidden]) { display: contents; }
  .column { width: 100%; max-width: 760px; margin: 0 auto; }
  header { flex: none; background: var(--bar); padding-top: env(safe-area-inset-top); z-index: 2; }
  header .column { display: flex; align-items: center; min-height: 54px; padding: 0 6px; }
  h1 { flex: 1; margin: 0; padding-left: 10px; font-size: 18px; font-weight: 650; }
  .brand { display: flex; align-items: center; gap: 10px; padding-left: 8px; }
  /* Only worth mentioning when it takes a while. */
  h1 small { font-size: 14px; font-weight: 400; color: var(--quiet); animation: appear 0.2s 1s both; }
  .update { flex: none; min-height: 34px; margin-right: 6px; padding: 0 14px; font-size: 15px; }
  .tools { display: contents; }
  /* Over the notes, so that they stay where they are when it goes away. */
  .pins { position: absolute; z-index: 2; inset: 0 0 auto; background: var(--bar); border-bottom: 1px solid var(--line); }
  .pins button { display: flex; align-items: center; gap: 10px; min-height: 40px; padding: 0 16px; text-align: left; color: var(--quiet); }
  .pins button:focus-visible { outline-offset: -2px; }
  .pins span { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 15px; color: var(--ink); }
  .pins small { font-size: 13px; font-variant-numeric: tabular-nums; }
  .stage { flex: 1; min-height: 0; position: relative; background: var(--canvas); overflow: hidden; }
  /* Five staff lines, the one decoration in the app. */
  .stage::before {
    content: ""; position: absolute; inset: 0; background: var(--staff);
    mask: url("/staff.svg") center/cover no-repeat;
  }
  .scroller { position: absolute; inset: 0; overflow: hidden auto; display: flex; flex-direction: column-reverse; overscroll-behavior: contain; }
  .list { margin: 0 auto auto; padding: 8px 0; }
  h2 { position: sticky; top: 6px; transition: top 0.18s; z-index: 1; margin: 10px 0 6px; font-size: 13px; font-weight: 550; text-align: center; pointer-events: none; }
  .pinned .scroller { scroll-padding-top: 41px; }
  .pinned .list { padding-top: 49px; }
  .stage:has(.pins) h2 { top: 47px; }
  h2 span { display: inline-block; padding: 3px 11px; border-radius: 12px; background: rgb(60 74 80 / 0.72); color: #fff; }
  .field { flex: 1; min-width: 0; }
  .icon-button:disabled { opacity: 0.35; cursor: default; background: none; }
  .count { flex: none; font-size: 14px; color: var(--quiet); font-variant-numeric: tabular-nums; white-space: nowrap; }
  .calendar { position: relative; overflow: hidden; }
  .calendar:focus-within { outline: 2px solid var(--link); outline-offset: -2px; }
  /* The browser's own date field, invisible over the icon. */
  .calendar input { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: pointer; }
  .calendar input::-webkit-calendar-picker-indicator { position: absolute; inset: 0; width: 100%; height: 100%; cursor: pointer; }
  .results { position: absolute; z-index: 2; inset: 0 0 auto; max-height: 45%; overflow: hidden auto; overscroll-behavior: contain; background: var(--bar); border-radius: 0 0 14px 14px; box-shadow: 0 6px 18px rgb(0 0 0 / 0.18); animation: appear 0.12s; }
  .pinlist { top: 41px; }
  .results ul { margin: 0; padding: 0; list-style: none; }
  .results li + li { border-top: 1px solid var(--line); }
  .results button { display: flex; align-items: baseline; gap: 14px; width: 100%; min-height: 46px; padding: 11px 16px; text-align: left; }
  .results button:focus-visible { outline-offset: -2px; }
  .results button span { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .results time { flex: none; font-size: 13px; color: var(--quiet); }
  .results [aria-current="true"] { background: color-mix(in srgb, var(--marigold) 26%, transparent); }
  .results i { flex: none; align-self: center; display: flex; color: var(--quiet); }
  .results b { font-weight: 600; }
  .results .kinds { display: flex; gap: 8px; padding: 8px 12px; border-bottom: 1px solid var(--line); }
  .kinds:last-child { border: 0; }
  .results .kinds button { width: auto; min-height: 36px; padding: 0 14px 0 10px; align-items: center; gap: 7px; border-radius: 18px; background: var(--field); font-size: 15px; }
  .results .kinds [aria-pressed="true"] { background: var(--marigold); color: var(--on-marigold); }
  .results button:active { background: var(--field); }
  .results p { margin: 0; padding: 14px 16px; color: var(--quiet); }
  @media (hover: hover) { .results button:not([aria-current="true"], [aria-pressed="true"]):hover { background: var(--field); } }
  /* A phone has room for the date only until something is found. */
  @media (max-width: 480px) { .spare { display: none; } }
  .empty { margin: 30vh auto 0; max-width: 30ch; text-align: center; color: var(--quiet); }
  .jump { position: absolute; right: 14px; bottom: 12px; background: var(--bar); box-shadow: 0 1px 4px rgb(0 0 0 / 0.25); visibility: hidden; opacity: 0; scale: 0.8; transition: 0.15s; transition-property: opacity, scale, visibility, background-color; }
  .away { visibility: visible; opacity: 1; scale: 1; }
  .jump::after { content: ""; position: absolute; top: 1px; right: 1px; width: 12px; height: 12px; border-radius: 50%; background: var(--marigold); box-shadow: 0 0 0 2px var(--bar); scale: 0; transition: scale 0.18s; }
  .unseen::after { scale: 1; }
  input::-webkit-search-cancel-button { appearance: none; width: 20px; height: 20px; background: var(--quiet); mask: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='none' stroke='%23000' stroke-width='2.2' stroke-linecap='round'%3E%3Cpath d='M6 6l12 12M18 6 6 18'/%3E%3C/svg%3E") center/contain; cursor: pointer; }
</style>
