<script lang="ts">
  import { untrack } from "svelte";
  import { MediaQuery, SvelteMap } from "svelte/reactivity";
  import type { Place } from "../lib/geo";
  import { DARK, draw, type Layers, LIGHT, project, read, shift, TILE, type Tile, tileUrl } from "../lib/map";
  import { mapsUrl, openLink } from "../lib/platform";
  import { ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  /**
   * A map of what is around a place. `always`: also when this device shows maps only after a tap.
   * With `move` the pin can be put elsewhere: it stays in the middle, and the map moves under it. `picked` is the zoom somebody chose.
   */
  let { place: p, always = false, move, picked = $bindable() }: { place: Place; always?: boolean; move?: (p: Place) => void; picked?: number } = $props();

  const CREDITS = [["OpenMapTiles", "https://www.openmaptiles.org/"], ["OpenStreetMap", "https://www.openstreetmap.org/copyright"]];
  let width = $state(0);
  let height = $state(0);
  let wanted = $state(false);
  const shown = $derived(always || ui.maps || wanted);
  /** Which part of the drawn town stands in for the map. Other places have other parts, and it stays while a live location moves. */
  // svelte-ignore state_referenced_locally
  const part = [p.lon, p.lat].map((n) => `${Math.floor(Math.abs(n) * 10_000) % 101}%`).join(" ");

  const cos = $derived(Math.cos((p.lat * Math.PI) / 180));
  /** Close enough to see the streets, and far enough to see all of where it can be. */
  const zoom = $derived(picked ?? Math.max(0, Math.min(13, Math.floor(Math.log2((39_136 * cos * 70) / Math.max(1, p.acc ?? 0))))));
  const radius = $derived(((p.acc ?? 0) * 2 ** zoom) / (39_136 * cos));
  const detail = $derived(2 ** ((zoom - 13) * 0.6));
  const [x, y] = $derived(project(p.lat, p.lon).map((n) => n * 2 ** zoom));

  let canvas = $state<HTMLCanvasElement>();
  const night = new MediaQuery("prefers-color-scheme: dark");
  /** What was downloaded, by address. */
  const loaded = new SvelteMap<string, Layers>();
  /** What the picture shows. It is moved and scaled to its place until there are tiles for a new one. */
  const nothing = { x: 0, y: 0, zoom: 0 };
  let drawn = $state.raw(nothing);
  const scale = $derived(2 ** (zoom - drawn.zoom));

  $effect(() => {
    if (!canvas || !width) return;
    const n = 2 ** zoom;
    const tiles: Tile[] = [];
    for (let i = Math.floor(x - width / 2 / TILE); i < x + width / 2 / TILE; i++)
      for (let j = Math.max(0, Math.floor(y - height / 2 / TILE)); j < Math.min(n, y + height / 2 / TILE); j++) {
        const url = tileUrl(zoom, ((i % n) + n) % n, j);
        const layers = loaded.get(url);
        if (layers) tiles.push({ layers, left: (i - x) * TILE + width / 2, top: (j - y) * TILE + height / 2 });
        else untrack(() => load(url));
      }
    if (!tiles.length) return;
    canvas.width = width * devicePixelRatio;
    canvas.height = height * devicePixelRatio;
    const c = canvas.getContext("2d")!;
    c.scale(devicePixelRatio, devicePixelRatio);
    draw(c, tiles, width, height, detail, night.current ? DARK : LIGHT, getComputedStyle(canvas).fontFamily);
    drawn = { x, y, zoom };
  });

  const CLOSEST = 14;
  const closer = (by: number) => (picked = Math.max(0, Math.min(CLOSEST, zoom + by)));
  /** Moves the pin over the map, by pixels. */
  function pan(right: number, down: number) {
    picked = zoom; // otherwise it would change, because the new place has no accuracy
    move!({ ...shift(p, right, down, zoom) });
  }

  /** Fingers on the map, or the mouse. */
  const fingers = new Map<number, { x: number; y: number }>();
  let dragged = false;
  /** How much closer the fingers want it than the zoom is, in levels. */
  let rest = 0;
  function zoomBy(levels: number) {
    rest += levels;
    // A bit more than a half, so that it doesn't jump there and back.
    if (Math.abs(rest) < 0.6) return;
    const by = Math.sign(rest);
    rest -= by;
    closer(by);
  }
  const spread = () => {
    const [a, b] = fingers.values();
    return b ? Math.hypot(a.x - b.x, a.y - b.y) : 0;
  };
  function down(e: PointerEvent & { currentTarget: HTMLElement }) {
    if (e.button) return;
    if (!fingers.size) (dragged = false), (rest = 0);
    else dragged = true;
    e.currentTarget.setPointerCapture(e.pointerId);
    fingers.set(e.pointerId, { x: e.clientX, y: e.clientY });
  }
  function drag(e: PointerEvent) {
    const from = fingers.get(e.pointerId);
    if (!from) return;
    const [right, below] = [from.x - e.clientX, from.y - e.clientY];
    if (!dragged && Math.hypot(right, below) < 5) return;
    dragged = true;
    const before = spread();
    fingers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    pan(right / fingers.size, below / fingers.size);
    if (before) zoomBy(Math.log2(Math.max(1, spread()) / before));
  }
  /** A tap puts the pin there. */
  function up(e: PointerEvent & { currentTarget: HTMLElement }) {
    if (!fingers.delete(e.pointerId) || dragged) return;
    const box = e.currentTarget.getBoundingClientRect();
    pan(e.clientX - box.left - width / 2, e.clientY - box.top - height / 2);
  }
  function wheel(e: WheelEvent) {
    e.preventDefault();
    // Two fingers on a touchpad come as a wheel with Ctrl, in small steps. Some mice count in lines.
    zoomBy(-e.deltaY * (e.ctrlKey ? 0.02 : e.deltaMode ? 0.2 : 0.006));
  }
  function key(e: KeyboardEvent) {
    const to = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] }[e.key];
    if (to) pan(to[0] * 20, to[1] * 20);
    else if (e.key === "+" || e.key === "=") closer(1);
    else if (e.key === "-") closer(-1);
    else return;
    e.preventDefault();
  }

  const asked = new Set<string>();
  async function load(url: string) {
    if (asked.has(url)) return;
    asked.add(url);
    try {
      const res = await fetch(url, { cache: "force-cache", referrerPolicy: "no-referrer" });
      if (res.ok) loaded.set(url, read(new Uint8Array(await res.arrayBuffer())));
    } catch {
      asked.delete(url); // no internet, or something that isn't a map. The pin and the text are still there.
    }
  }
</script>

{#snippet picture()}
  <canvas class={{ drawn: drawn !== nothing }} bind:this={canvas} style:transform="translate({(drawn.x * scale - x) * TILE}px, {(drawn.y * scale - y) * TILE}px) scale({scale})"></canvas>
  {#if radius > 12}<span class="near" style:width="{radius * 2}px"></span>{/if}
  <svg class="pin" width="34" height="42" viewBox="0 0 34 42" aria-hidden="true"><path d="M17 40C8 29 2 23 2 16a15 15 0 0 1 30 0c0 7-6 13-15 24z" /><circle cx="17" cy="16" r="5.500" /></svg>
{/snippet}

<div class={["map", move && "movable"]} bind:clientWidth={width} bind:clientHeight={height}>
  {#if shown && move}
    <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions -->
    <div class="ground" role="application" tabindex="0" aria-label="Map, arrow keys move the pin" onpointerdown={down} onpointermove={drag} onpointerup={up}
      onpointercancel={(e) => fingers.delete(e.pointerId)} onwheel={wheel} onkeydown={key}>{@render picture()}</div>
    <div class="zoom">
      <button type="button" aria-label="Zoom in" disabled={zoom >= CLOSEST} onclick={() => closer(1)}><Icon name="plus" size={20} /></button>
      <button type="button" aria-label="Zoom out" disabled={!zoom} onclick={() => closer(-1)}><Icon name="minus" size={20} /></button>
    </div>
  {:else if shown}
    <a href={mapsUrl(p)} target="_blank" rel="noopener noreferrer" aria-label="Open in maps" onclick={(e) => openLink(e, mapsUrl(p))}>{@render picture()}</a>
  {/if}
  {#if shown}
    <span class="credit">{#each CREDITS as [name, url], i}{i ? " © " : "© "}<a href={url} target="_blank" rel="noopener noreferrer" onclick={(e) => openLink(e, url)}>{name}</a>{/each}</span>
  {:else}
    <button type="button" class="show" onclick={() => (wanted = true)}><span class="town" style:background-position={part}></span><span class="label"><Icon name="pin" size={20} />Show map</span></button>
  {/if}
</div>

<style>
  .map { position: relative; height: 180px; overflow: hidden; background: light-dark(#efebe2, #23292c); }
  .map.movable { height: 240px; }
  .map > a, .ground { position: absolute; inset: 0; outline-offset: -3px; }
  .ground { cursor: grab; touch-action: none; user-select: none; -webkit-user-select: none; }
  .ground:active { cursor: grabbing; }
  .zoom { position: absolute; right: 8px; top: 8px; display: grid; border-radius: 10px; background: var(--bar); box-shadow: 0 1px 4px rgb(0 0 0 / 0.25); }
  .zoom button { width: 40px; height: 40px; display: grid; place-items: center; }
  .zoom button:disabled { opacity: 0.4; cursor: default; }
  canvas { width: 100%; height: 100%; opacity: 0; transition: opacity 0.2s; }
  .drawn { opacity: 1; }
  .near { position: absolute; left: 50%; top: 50%; aspect-ratio: 1; translate: -50% -50%; border: 1.5px solid rgb(125 80 0 / 0.55); border-radius: 50%; background: rgb(246 178 27 / 0.2); }
  .pin { position: absolute; left: 50%; top: 50%; translate: -50% -40px; fill: var(--marigold); stroke: #1c2326; stroke-width: 2.500; filter: drop-shadow(0 2px 2px rgb(0 0 0 / 0.3)); }
  .pin circle { fill: #1c2326; stroke: none; }
  .credit { position: absolute; right: 0; bottom: 0; padding: 1px 6px; border-radius: 6px 0 0; background: light-dark(rgb(255 255 255 / 0.8), rgb(28 35 38 / 0.8)); color: var(--ink); font-size: 11px; line-height: 1.5; }
  .credit a { color: inherit; text-decoration: none; }
  .show { position: absolute; inset: 0; width: 100%; display: grid; place-items: center; outline-offset: -3px; }
  .town { position: absolute; inset: 0; background-image: url("/map.webp"); background-size: 1024px; }
  .label { position: relative; display: flex; align-items: center; gap: 8px; padding: 8px 16px 8px 12px; border-radius: 20px; background: var(--bar); box-shadow: 0 1px 4px rgb(0 0 0 / 0.25); font-weight: 550; }
  @media (prefers-color-scheme: dark) { .town { filter: invert(1) hue-rotate(180deg) brightness(0.92) contrast(0.86); } }
</style>
