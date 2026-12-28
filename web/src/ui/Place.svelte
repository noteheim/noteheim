<script lang="ts">
  import { isLive, metres, type Place } from "../lib/geo";
  import { mapsUrl, openLink } from "../lib/platform";
  import { ago } from "../lib/text";

  /** `waiting`: somebody looks at it here, and the device that is there can still answer. */
  let { place: p, waiting = false, always = false, stop }: { place: Place; waiting?: boolean; always?: boolean; stop?: () => void } = $props();

  let now = $state(Date.now());
  const live = $derived(isLive(p, now));
  $effect(() => {
    if (!isLive(p)) return void (now = Date.now());
    const timer = setInterval(() => (now = Date.now()), 5000);
    return () => clearInterval(timer);
  });

  const left = $derived.by(() => {
    const minutes = Math.ceil((p.live! - now) / 60_000);
    return minutes < 60 ? `${minutes} min` : `${Math.floor(minutes / 60)} h${minutes % 60 ? ` ${minutes % 60} min` : ""}`;
  });
  const clock = (t: number) => {
    const today = new Date(t).toDateString() === new Date(now).toDateString();
    return new Date(t).toLocaleString([], { ...(!today && { day: "numeric", month: "short" }), hour: "numeric", minute: "2-digit" });
  };
</script>

{#await import("./Map.svelte")}<div class="map"></div>{:then { default: Map }}<Map place={p} {always} />{/await}
<div class="about">
  <div>
    <strong>{#if live}<span class="dot"></span>{/if}{p.live ? "Live location" : "Location"}</strong>
    {#if p.live && !live}<p>Ended {clock(p.live)}</p>
    {:else if p.live}<p>{left} left</p>
      <!-- `now` is read, so that it changes with time -->
      <p>{waiting && now - p.at! > 45_000 ? "Waiting for the device…" : `Updated ${now && ago(p.at!)}`}</p>
    {:else if p.acc !== null}<p>Accurate to about {metres(p.acc)}</p>{/if}
  </div>
  {#if live && stop}<button onclick={stop}>Stop</button>{/if}
  <a href={mapsUrl(p)} target="_blank" rel="noopener noreferrer" onclick={(e) => openLink(e, mapsUrl(p))}>Open in maps</a>
</div>

<style>
  .map { height: 180px; }
  .about { display: flex; align-items: center; gap: 6px 14px; }
  .about > div { flex: 1; min-width: 0; }
  strong { display: flex; align-items: center; gap: 7px; font-weight: 600; }
  p { margin: 0; font-size: 13px; color: var(--quiet-on-note); }
  a, button { flex: none; font-size: 15px; font-weight: 550; min-height: 36px; display: grid; place-items: center; }
  button { color: var(--danger); }
  .dot { width: 9px; height: 9px; border-radius: 50%; background: #2f9e44; animation: beat 2s ease-in-out infinite; }
  @keyframes beat { 50% { opacity: 0.35; } }
</style>
