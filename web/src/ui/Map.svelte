<script lang="ts">
  import type { Place } from "../lib/geo";
  import { mapsUrl, openLink, tileUrl } from "../lib/platform";
  import { ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  /** A few pictures from OpenStreetMap around a place. `always`: also when this device shows maps only after a tap. */
  let { place: p, always = false }: { place: Place; always?: boolean } = $props();

  const TILE = 256;
  let width = $state(0);
  let height = $state(0);
  let wanted = $state(false);
  const shown = $derived(always || ui.maps || wanted);
  /** Which part of the drawn town stands in for the map. Other places have other parts, and it stays while a live location moves. */
  // svelte-ignore state_referenced_locally
  const part = [p.lon, p.lat].map((n) => `${Math.floor(Math.abs(n) * 10_000) % 101}%`).join(" ");

  const cos = $derived(Math.cos((p.lat * Math.PI) / 180));
  /** Close enough to see the streets, and far enough to see all of where it can be. */
  const zoom = $derived(Math.max(2, Math.min(15, Math.floor(Math.log2((156_543 * cos * 70) / Math.max(1, p.acc ?? 0))))));
  const radius = $derived(((p.acc ?? 0) * 2 ** zoom) / (156_543 * cos));
  /** Web Mercator ends at 85 degrees. */
  const y = $derived(((1 - Math.asinh(Math.tan((Math.max(-85, Math.min(85, p.lat)) * Math.PI) / 180)) / Math.PI) / 2) * 2 ** zoom);
  const x = $derived(((p.lon + 180) / 360) * 2 ** zoom);

  const tiles = $derived.by(() => {
    const list: { key: string; src: string; left: number; top: number }[] = [];
    if (!shown || !width) return list;
    const n = 2 ** zoom;
    for (let i = Math.floor(x - width / 2 / TILE); i < x + width / 2 / TILE; i++)
      for (let j = Math.max(0, Math.floor(y - height / 2 / TILE)); j < Math.min(n, y + height / 2 / TILE); j++)
        list.push({ key: `${zoom} ${i} ${j}`, src: tileUrl(zoom, ((i % n) + n) % n, j), left: (i - x) * TILE, top: (j - y) * TILE });
    return list;
  });
</script>

<div class="map" bind:clientWidth={width} bind:clientHeight={height}>
  {#if shown}
    <a href={mapsUrl(p)} target="_blank" rel="noopener noreferrer" aria-label="Open in maps" onclick={(e) => openLink(e, mapsUrl(p))}>
      {#each tiles as t (t.key)}
        <!-- OpenStreetMap only gives them to pages that say who they are, which is the address of this server. -->
        <img src={t.src} alt="" width={TILE} height={TILE} draggable="false" referrerpolicy="strict-origin-when-cross-origin" style:left="calc(50% + {t.left}px)" style:top="calc(50% + {t.top}px)" />
      {/each}
      {#if radius > 12}<span class="near" style:width="{radius * 2}px"></span>{/if}
      <svg class="pin" width="34" height="42" viewBox="0 0 34 42" aria-hidden="true"><path d="M17 40C8 29 2 23 2 16a15 15 0 0 1 30 0c0 7-6 13-15 24z" /><circle cx="17" cy="16" r="5.500" /></svg>
    </a>
    <a class="credit" href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener noreferrer" onclick={(e) => openLink(e, "https://www.openstreetmap.org/copyright")}>© OpenStreetMap contributors</a>
  {:else}
    <button onclick={() => (wanted = true)}><span class="town" style:background-position={part}></span><span class="label"><Icon name="pin" size={20} />Show map</span></button>
  {/if}
</div>

<style>
  .map { position: relative; height: 180px; overflow: hidden; background: light-dark(#e6e3dc, #23292c); }
  a:first-child { position: absolute; inset: 0; outline-offset: -3px; }
  img { position: absolute; max-width: none; user-select: none; -webkit-user-drag: none; animation: appear 0.15s; }
  .near { position: absolute; left: 50%; top: 50%; aspect-ratio: 1; translate: -50% -50%; border: 1.5px solid rgb(125 80 0 / 0.55); border-radius: 50%; background: rgb(246 178 27 / 0.2); }
  .pin { position: absolute; left: 50%; top: 50%; translate: -50% -40px; fill: var(--marigold); stroke: #1c2326; stroke-width: 2.500; filter: drop-shadow(0 2px 2px rgb(0 0 0 / 0.3)); }
  .pin circle { fill: #1c2326; stroke: none; }
  .credit { position: absolute; right: 0; bottom: 0; padding: 1px 6px; border-radius: 6px 0 0; background: light-dark(rgb(255 255 255 / 0.8), rgb(28 35 38 / 0.8)); color: var(--ink); font-size: 11px; line-height: 1.5; text-decoration: none; }
  button { position: absolute; inset: 0; width: 100%; display: grid; place-items: center; outline-offset: -3px; }
  .town { position: absolute; inset: 0; background-image: url("/map.webp"); background-size: 1024px; }
  .label { position: relative; display: flex; align-items: center; gap: 8px; padding: 8px 16px 8px 12px; border-radius: 20px; background: var(--bar); box-shadow: 0 1px 4px rgb(0 0 0 / 0.25); font-weight: 550; }
  @media (prefers-color-scheme: dark) { img, .town { filter: invert(1) hue-rotate(180deg) brightness(0.92) contrast(0.86); } }
</style>
