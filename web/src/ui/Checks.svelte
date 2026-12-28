<script lang="ts">
  import type { List } from "../lib/list";
  import Rich from "./Rich.svelte";

  /** A checklist to look at. Without `tick` it can't be changed. */
  let { list, search = "", limit = Infinity, tick, more }: { list: List; search?: string; limit?: number; tick?: (row: number) => void; more?: () => void } = $props();

  const items = $derived(list.rows.filter((r) => r.done !== null && r.text));
  const done = $derived(items.filter((r) => r.done).length);
  /** One or two more aren't worth a button. */
  const shown = $derived(list.rows.length > limit + 2 ? list.rows.slice(0, limit) : list.rows);
</script>

{#if list.title}
  <div class="head">
    <strong><Rich text={list.title} {search} /></strong>
    {#if items.length}<span class="done">{done} of {items.length}</span>{/if}
  </div>
{/if}
<ul>
  {#each shown as r, i}
    <li>
      {#if r.done === null}<p><Rich text={r.text} {search} /></p>
      {:else if r.text}
        <label class={{ ticked: r.done }}>
          <input class="tick" type="checkbox" checked={r.done} disabled={!tick} onchange={() => tick!(i)} />
          <span><Rich text={r.text} {search} /></span>
        </label>
      {/if}
    </li>
  {/each}
</ul>
{#if shown.length < list.rows.length}<button class="more" onclick={more}>Show all {list.rows.length}</button>{/if}

<style>
  .head { display: flex; align-items: baseline; gap: 14px; }
  strong { flex: 1; min-width: 0; font-weight: 650; }
  .done { flex: none; margin-left: auto; font-size: 13px; color: var(--quiet-on-note); font-variant-numeric: tabular-nums; }
  ul { margin: 2px 0 0; padding: 0; list-style: none; }
  label { display: flex; align-items: flex-start; gap: 10px; margin: 0 -11px; padding: 5px 11px; cursor: pointer; }
  label:has(:disabled) { cursor: default; }
  p { margin: 0; padding: 5px 0; }
  .tick { margin-top: 1px; }
  label span { min-width: 0; transition: color 0.12s; }
  .ticked span { color: var(--quiet-on-note); text-decoration: line-through; }
  .more { min-height: 32px; color: var(--link); font-weight: 600; }
  @media (hover: hover) { label:not(:has(:disabled)):hover { background: color-mix(in srgb, var(--ink) 5%, transparent); } }
  @media (pointer: coarse) { label { padding-block: 8px; } p { padding-block: 8px; } .more { min-height: 44px; } }
</style>
