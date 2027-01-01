<script lang="ts">
  import { ApiError } from "../lib/api";
  import { buy, getPlans, type Plans } from "../lib/cloud";
  import { store } from "../lib/store.svelte";
  import type { PlanName } from "../lib/types";
  import { fade, leave, smooth, ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  let dialog: HTMLDialogElement;
  let plans = $state.raw<Plans | null>(null);
  let failed = $state("");
  let busy = $state(false);
  const mine = $derived(store.me?.plan ?? "free");

  const load = async () => {
    failed = "";
    try {
      plans = await getPlans();
    } catch {
      failed = "The plans can't be loaded. Check your connection.";
    }
  };
  void load();

  async function get(id: PlanName, yearly?: boolean) {
    if (busy) return;
    busy = true;
    failed = "";
    try {
      const done = await buy(id, yearly);
      if (done) dialog.close();
      else if (done === false) ui.say("Finish it on the page that has just opened", 8000);
    } catch (e) {
      failed = e instanceof ApiError ? e.message : "The server can't be reached.";
    }
    busy = false;
  }

  // Paid in another window, and the server says so here.
  const before = store.me?.plan;
  $effect(() => {
    if (mine === before) return;
    ui.say(`You're on ${plans?.plans.find((p) => p.id === mine)?.name ?? mine} now`);
    dialog.close();
  });

  const open = (d: HTMLDialogElement) => ((dialog = d), d.showModal(), d.focus());
</script>

<dialog aria-labelledby="plans-title" tabindex="-1" {@attach open} {@attach smooth} out:leave|global onclose={() => (ui.plans = null)} onpointerdown={(e) => e.target === dialog && dialog.close()}>
  <header>
    <h1 id="plans-title">Plans</h1>
    <button class="icon-button" aria-label="Close" onclick={() => dialog.close()}><Icon name="close" /></button>
  </header>
  <div class="page">
    {#if failed}<p class="danger" role="alert">{failed}</p>{/if}
    {#if plans}
      {#if ui.plans && plans[ui.plans]}<p class="why">{plans[ui.plans]}</p>{/if}
      <div class="plans" in:fade style:--rows={plans.rows.length + 5}>
        {#each plans.plans as p, i (p.id)}
          {const yearly = $derived(p.id === mine && store.me?.yearly)}
          {const [price, billed] = $derived(((yearly && p.year?.price) || p.price).split(", "))}
          <section class={[p.id, { mine: p.id === mine }]} aria-labelledby="plan-{p.id}">
            <svg viewBox="0 0 360 104" aria-hidden="true"><polygon points="0,105 0,98 180,18 360,98 360,105" /><path d="M4 96 204 7M356 96 156 7" /></svg>
            <h2 id="plan-{p.id}">{p.name}<strong>{price.split(" ")[0]} <span>{price.split(" ").slice(1).join(" ")}</span></strong></h2>
            <div class="billed">
              {#if p.year && !yearly}{#if plans.soon}{p.year.button}{:else}<button onclick={() => get(p.id, true)} disabled={busy}>{p.year.button}</button>{/if}
              {:else}{billed}{/if}
            </div>
            <p>{p.note}</p>
            <div class="action">
              {#if p.id === mine}<Icon name="check" size={20} />Your plan
              {:else if p.id !== "free" && plans.soon}<Icon name="clock" size={20} />{plans.soon}
              {:else if p.id !== "free"}<button onclick={() => get(p.id)} disabled={busy}>{p.button}</button>{/if}
            </div>
            {#each plans.rows as r (r.name)}
              <div class="row"><small>{r.name}</small>{r.values[i]}</div>
            {/each}
          </section>
        {/each}
      </div>
      <div class="notes">
        {#each plans.notes as n (n.title)}<p><strong>{n.title}</strong> {n.text}</p>{/each}
        <p class="small">{plans.small}</p>
      </div>
    {:else if failed}
      <button class="secondary" onclick={load}>Try again</button>
    {:else}
      <p class="late">Loading…</p>
    {/if}
  </div>
</dialog>

<style>
  dialog { --top: min(8dvh, 72px); width: min(100% - 32px, 860px); max-width: none; max-height: calc(100dvh - 2 * var(--top)); margin: var(--top) auto auto; padding: 0; border: 0; border-radius: 16px; background: var(--canvas); color: var(--ink); overflow: hidden; outline: none; }
  dialog { display: flex; flex-direction: column; }
  header { flex: none; display: flex; align-items: center; padding: 8px; }
  h1 { flex: 1; margin: 0 0 0 16px; font-size: 20px; font-weight: 650; }
  .page { flex: auto; min-height: 0; overflow: hidden auto; overscroll-behavior: contain; padding: 0 24px 24px; }
  p { margin: 0; font-size: 15px; color: var(--quiet); }
  p.danger { margin-bottom: 12px; color: var(--danger); }
  .why { margin-bottom: 20px; font-size: 16px; color: var(--ink); }
  /* The logo's roof over every plan, because what it gives you is space. The same rows are next to each other to compare. */
  .plans { display: grid; grid-template-columns: repeat(3, 1fr); grid-template-rows: repeat(var(--rows), auto); gap: 0 16px; margin-top: 4px; }
  section { display: grid; grid-row: span var(--rows); grid-template-rows: subgrid; --wall: var(--bar); --soft: var(--quiet); --rule: var(--line); }
  .plus { --wall: var(--marigold); --soft: #5a4108; --rule: rgb(28 35 38 / 0.2); color: var(--on-marigold); }
  .power { --wall: light-dark(#1c2326, #2f3a3f); --soft: #a9b5b9; --rule: rgb(255 255 255 / 0.16); color: #fff; }
  section > * { padding-inline: 18px; background: var(--wall); }
  section > svg { display: block; width: 100%; height: auto; padding: 0; background: none; overflow: visible; }
  polygon { fill: var(--wall); }
  path { stroke: light-dark(#1c2326, #e8edee); stroke-width: 13; stroke-linecap: round; }
  .action :global(path) { stroke: currentColor; stroke-width: inherit; }
  h2 { margin: 0; padding-top: 4px; font-size: 17px; font-weight: 600; }
  h2 strong { display: block; font-size: 38px; line-height: 1.15; font-weight: 700; letter-spacing: -0.04em; }
  h2 span { font-size: 16px; font-weight: 500; letter-spacing: 0; }
  section > p { padding-block: 4px 14px; font-size: 14px; color: var(--soft); }
  .action { min-height: 60px; padding-bottom: 16px; display: flex; align-items: center; gap: 6px; font-weight: 600; }
  .action button { width: 100%; min-height: 44px; border-radius: 10px; background: #1c2326; color: #fff; font-weight: 600; }
  .power .action button { background: #fff; color: #1c2326; }
  .billed { font-size: 15px; line-height: 22px; font-weight: 600; }
  /* Taller than it looks, for fingers. */
  .billed button { position: relative; padding: 0; background: none; color: inherit; font: inherit; text-align: start; text-decoration: underline; text-decoration-color: var(--soft); text-underline-offset: 3px; }
  .billed button::after { content: ""; position: absolute; inset: -11px 0; }
  .billed button:hover { text-decoration-color: currentColor; }
  :is(.action, .billed) button:disabled { opacity: 0.5; cursor: default; }
  .row { padding-block: 9px; font-size: 15px; font-weight: 500; }
  .row::before { content: ""; display: block; margin-bottom: 9px; border-top: 1px solid var(--rule); }
  small { display: block; font-size: 13px; font-weight: 400; color: var(--soft); }
  section > :last-child { padding-bottom: 16px; border-radius: 0 0 14px 14px; }
  .notes { display: grid; gap: 10px; margin-top: 24px; max-width: 65ch; }
  .notes strong { color: var(--ink); font-weight: 600; }
  .notes .small { font-size: 13px; }
  @media (max-width: 680px) {
    dialog { width: 100%; height: 100%; max-height: none; margin: 0; border-radius: 0; animation-name: rise; }
    header { padding-top: calc(8px + env(safe-area-inset-top)); }
    .page { padding-bottom: calc(24px + env(safe-area-inset-bottom)); }
    .plans { grid-template: none / 1fr; gap: 36px; }
    section { grid-row: auto; grid-template-rows: none; }
    .mine { order: 1; }
  }
</style>
