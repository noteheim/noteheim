<script lang="ts">
  import type { Snippet } from "svelte";
  import { ApiError } from "../lib/api";
  import type { OwnPoll } from "../lib/ownpoll";
  import { NAME, OPTION, OPTIONS, shuffled, tally } from "../lib/poll";
  import { VisitedPoll, type Poll } from "../lib/polls.svelte";
  import { fade, leave, ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";
  import Rich from "./Rich.svelte";

  /** A poll in the chat, and behind both of its links. `votes`: this person may vote. `end` goes to the end of the last line. */
  let { poll, owner = false, votes, search = "", pruning = false, end }: { poll: Poll; owner?: boolean; votes: boolean; search?: string; pruning?: boolean; end?: Snippet } = $props();
  const uid = $props.id();

  const s = $derived(poll.state);
  /** The account sees the results from the start, so it has to say that it wants to vote. */
  let choosing = $state(false);
  let picked = $state.raw<number[]>([]);
  const open = $derived(votes && !s.over && !pruning && (!s.mine || s.revote));
  const voting = $derived(open && (choosing || !s.results));
  const options = $derived(s.shuffle && votes && !owner ? shuffled(s.options, poll.voter) : s.options);
  const counted = $derived(tally(s.options.map((o) => o.id), s.ballots.values(), s.multiple));
  const named = $derived(s.names === "all" || (owner && s.names === "owner"));
  const total = $derived(s.results ? counted.voters : s.votes);
  /** Only those that are still there. */
  const chosen = $derived(picked.filter((id) => s.options.some((o) => o.id === id)));

  const when = (t: number) => new Date(t).toLocaleString([], { day: "numeric", month: "short", ...(new Date(t).getFullYear() !== new Date().getFullYear() && { year: "numeric" }), hour: "numeric", minute: "2-digit" });
  const about = $derived([
    s.names === "none" ? "Anonymous" : s.names === "owner" ? (owner ? "Only you see the names" : "Only the author sees the names") : "",
    voting && s.multiple ? "Choose one or more" : "",
    s.until ? `${s.over ? "Ended" : "Ends"} ${when(s.until)}` : "",
  ].filter(Boolean).join(" · "));

  let busy = $state(false);
  let problem = $state("");
  async function run(action: () => Promise<unknown>) {
    if (busy) return false;
    busy = true;
    problem = "";
    try {
      await action();
      return true;
    } catch (e) {
      problem = e instanceof ApiError ? e.message : "The server can't be reached.";
      return false;
    } finally {
      busy = false;
    }
  }

  /** The question for the name is open. */
  let asking = $state(false);
  let name = $state("");
  function choose() {
    picked = s.mine?.choices ?? [];
    choosing = true;
  }
  function pick(id: number, on: boolean) {
    picked = !s.multiple ? [id] : on ? [...picked, id] : picked.filter((p) => p !== id);
  }
  function submit() {
    if (s.names === "none") return void send();
    name ||= s.mine?.name || (poll instanceof VisitedPoll ? poll.name : "");
    asking = true;
  }
  const send = async () => {
    if (await run(() => poll.vote(chosen, name))) choosing = false;
  };

  /** Null while nobody adds an option. */
  let added = $state<string | null>(null);
  async function add(e: SubmitEvent) {
    e.preventDefault();
    if (!added?.trim()) return void (added = null);
    await run(async () => {
      const id = await poll.add(added!);
      pick(id, true);
      added = null;
    });
  }

  async function remove(id: number, text: string) {
    const n = counted.by.get(id)!.length;
    const lost = n ? ` and its ${n === 1 ? "vote" : `${n} votes`}` : "";
    if (await ui.ask(`Delete "${text}"${lost}?${n ? " Whoever voted only for it can vote again." : ""}`, "Delete")) await run(() => (poll as OwnPoll).remove(id));
  }

  /** How many names are shown, by option. */
  let shown = $state<Record<number, number>>({});
  const show = (d: HTMLDialogElement) => d.showModal();
  const focus = (el: HTMLInputElement) => el.focus();
  /** A long press on the note opens its menu, but not on a dialog over it. */
  const stop = (e: Event) => e.stopPropagation();
</script>

<svelte:element this={owner ? "strong" : "h1"} class="question" id="{uid}-question"><Rich text={s.question} {search} /></svelte:element>
{#if about}<p class="about">{about}</p>{/if}
{#if voting}
  <ul in:fade role={s.multiple ? "group" : "radiogroup"} aria-labelledby="{uid}-question">
    {#each options as { id, text } (id)}
      <li>
        <label class="choice">
          <input class="tick" type={s.multiple ? "checkbox" : "radio"} name={uid} checked={chosen.includes(id)} disabled={busy} onchange={(e) => pick(id, e.currentTarget.checked)} />
          <span><Rich {text} {search} /></span>
        </label>
      </li>
    {/each}
  </ul>
  {#if s.adding && s.options.length < OPTIONS}
    {#if added === null}
      <button class="add" onclick={() => (added = "")}><Icon name="plus" size={20} />Add an option</button>
    {:else}
      <form class="adding" onsubmit={add}>
        <input class="field" aria-label="New option" placeholder="New option" maxlength={OPTION} bind:value={added} {@attach focus} onkeydown={(e) => e.key === "Escape" && (e.stopPropagation(), (added = null))} />
        <button class="secondary" disabled={busy}>Add</button>
      </form>
    {/if}
  {/if}
{:else}
  <ul in:fade aria-labelledby="{uid}-question">
    {#each options as { id, text } (id)}
      {const voters = $derived(counted.by.get(id)!)}
      {const part = $derived(counted.voters ? Math.round((voters.length / counted.voters) * 100) : 0)}
      {const mine = $derived(s.mine?.choices.includes(id))}
      {const wrong = $derived(mine && s.right !== null && s.right !== id)}
      {const limit = $derived(shown[id] ?? 5)}
      <li class={{ right: s.right === id, wrong }}>
        <div class="result">
          <span class="part">{part}%</span>
          <span class="option"><Rich {text} {search} />
            {#if s.right === id}<span class="mark" role="img" aria-label="Correct answer" title="Correct answer"><Icon name="check" size={18} /></span>{:else if wrong}<span class="mark" role="img" aria-label="Your vote, wrong" title="Your vote, wrong"><Icon name="close" size={18} /></span>{/if}</span>
          {#if mine}<span class="yours">Your vote</span>{/if}
          <span class="number" title={voters.length === 1 ? "1 vote" : `${voters.length} votes`}>{voters.length}</span>
          {#if pruning}<button class="icon-button" aria-label="Delete {text}" title={s.right === id ? "The correct answer can't be deleted" : ""} disabled={busy || s.right === id || s.options.length < 2} onclick={() => remove(id, text)}><Icon name="trash" size={20} /></button>{/if}
        </div>
        <div class="bar" aria-hidden="true"><div style:width="{part}%"></div></div>
        {#if named && voters.length}
          <p class="names">{voters.slice(0, limit).map(poll.nameOf).join(", ")}{#if voters.length > limit}{" "}<button onclick={() => (shown[id] = limit + 100)}>and {voters.length - limit} more</button>{/if}</p>
        {/if}
      </li>
    {/each}
  </ul>
{/if}
{#if problem || poll.problem}<p class="danger" role="alert">{problem || poll.problem}</p>{/if}
<div class="last">
  {#if pruning}<button class="secondary" onclick={() => (ui.pruning = "")}>Done</button>
  {:else if voting}
    <button class="primary" disabled={!chosen.length || busy} onclick={submit}>Vote</button>
    {#if s.results}<button class="secondary" onclick={() => (choosing = false)}>Cancel</button>{/if}
  {:else if open && poll.known}<button class="secondary" onclick={choose}>{s.mine ? "Change vote" : "Vote"}</button>{/if}
  <span class="total" role="status">{!poll.known && owner ? "" : total === 1 ? "1 vote" : total ? `${total.toLocaleString()} votes` : "No votes yet"}</span>
  {@render end?.()}
</div>

{#key asking && {}}{#if asking}
  <dialog aria-labelledby="{uid}-name" {@attach show} out:leave|global onclose={(e) => ((asking = false), e.currentTarget.returnValue === "yes" && send())} ontouchstart={stop} oncontextmenu={stop} onpointerdown={(e) => e.target === e.currentTarget && e.currentTarget.close()}>
    <form method="dialog">
      <label><span id="{uid}-name">Your name</span><input class="field" required pattern=".*\S.*" title="Your name" maxlength={NAME} autocomplete="name" bind:value={name} {@attach focus} /></label>
      <p>{s.names === "all" ? "Everybody who sees the results sees it next to your vote." : owner ? "Only you see it." : "Only the author of the poll sees it."}</p>
      <div class="buttons"><button class="secondary" type="button" onclick={(e) => e.currentTarget.closest("dialog")!.close()}>Cancel</button><button class="primary" value="yes">Vote</button></div>
    </form>
  </dialog>
{/if}{/key}

<style>
  .question { display: block; margin: 0; font-size: 16px; line-height: 1.35; font-weight: 650; }
  p { margin: 0; }
  .about { margin-top: 1px; font-size: 13px; color: var(--quiet-on-note); }
  ul { margin: 6px 0 0; padding: 0; list-style: none; }
  .choice { display: flex; align-items: flex-start; gap: 10px; margin: 0 -11px; padding: 7px 11px; cursor: pointer; }
  .choice .tick { margin-top: 1px; }
  .choice span { min-width: 0; }
  .add { display: flex; align-items: center; gap: 10px; min-height: 36px; color: var(--quiet-on-note); }
  .add:hover { color: var(--ink); }
  .adding { display: flex; align-items: center; gap: 8px; margin: 4px 0; }
  .adding .field { flex: 1; min-width: 0; background: color-mix(in srgb, var(--ink) 7%, transparent); }
  .adding .secondary { min-height: 44px; }
  .secondary { background: color-mix(in srgb, var(--ink) 9%, transparent); }
  li:has(.result) { padding: 5px 0; }
  .result { display: flex; align-items: baseline; gap: 10px; }
  .result .icon-button { align-self: center; margin: -8px -8px -8px -6px; }
  .icon-button:disabled { opacity: 0.35; cursor: default; }
  .part { flex: none; min-width: 40px; font-size: 14px; font-weight: 650; font-variant-numeric: tabular-nums; }
  .option { flex: 1; min-width: 0; }
  .mark { display: inline-block; vertical-align: -4px; }
  .yours, .number, .names, .total { font-size: 13px; color: var(--quiet-on-note); }
  .yours { flex: none; }
  .number { flex: none; font-variant-numeric: tabular-nums; }
  .bar { height: 5px; margin: 4px 0 0 50px; border-radius: 3px; background: color-mix(in srgb, var(--ink) 10%, transparent); overflow: hidden; }
  .bar div { height: 100%; border-radius: 3px; background: var(--marigold); transition: width 0.3s; }
  .right { --good: light-dark(#1e7a3c, #6fd08c); }
  .right .mark { color: var(--good); }
  .right .bar div { background: var(--good); }
  .wrong .mark { color: var(--danger); }
  .wrong .bar div { background: var(--danger); }
  .names { margin: 3px 0 0 50px; user-select: text; }
  .names button { color: var(--link); font-weight: 600; }
  p.danger { padding-top: 6px; font-size: 14px; }
  .last { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-top: 8px; }
  .total { flex: 1; }
  .last .primary { min-height: 40px; }
  .last > :global(.stamp) { align-self: flex-end; margin: 0 -3px -3px auto; }
  dialog { width: min(100% - 32px, 360px); padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); --quiet-on-note: var(--quiet); user-select: auto; }
  dialog form { display: grid; gap: 10px; padding: 20px; }
  dialog label { display: grid; gap: 8px; font-weight: 600; }
  dialog p { font-size: 14px; color: var(--quiet); }
  .buttons { display: flex; justify-content: flex-end; gap: 10px; margin-top: 4px; }
  .buttons button { min-height: 44px; }
  @media (hover: hover) { .choice:hover { background: color-mix(in srgb, var(--ink) 5%, transparent); } }
  @media (pointer: coarse) { .choice { padding-block: 10px; } .add { min-height: 44px; } .names button { padding-block: 6px; } }
</style>
