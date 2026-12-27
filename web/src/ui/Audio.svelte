<script module lang="ts">
  /** Only one plays at a time. */
  let playing: HTMLAudioElement | undefined;
  const RATES = [1, 1.5, 2];
</script>

<script lang="ts">
  import type { Snippet } from "svelte";
  import { formatDuration } from "../lib/media";
  import { play } from "../lib/platform";
  import { bars, unpack } from "../lib/wave";
  import type { FileInfo } from "../lib/types";
  import Icon from "./Icon.svelte";

  /** `here`: the file is only on this device yet. `src`: it's already open, on the page of a public link. `children` are above the wave, `end` is at the end of the line under it. */
  let { file: f, here = false, src = "", note = "", onfirst, children, end }: { file: FileInfo; here?: boolean; src?: string; note?: string; onfirst?: () => void; children?: Snippet; end?: Snippet } = $props();

  let el: HTMLAudioElement;
  /** Nothing is downloaded before somebody wants to hear it. */
  let release: (() => void) | undefined;
  let wanted = $state(false);
  let ready = $state(false);
  let failed = $state(false);
  let at = $state(0);
  let length = $state(0);
  let rate = $state(Number(localStorage.getItem("rate")) || 1);
  const total = $derived(f.duration || length);
  const path = $derived(bars(unpack(f.waveform)));

  function toggle() {
    if (wanted) return el.pause(), void (wanted = false);
    if (playing !== el) playing?.pause();
    playing = el;
    wanted = true;
    if (!release || failed) {
      failed = false;
      release?.();
      if (src) (el.src = src), (release = () => el.removeAttribute("src"));
      else release = play(f, here)(el);
      onfirst?.();
    }
    // Safari only allows it during the press, also when the sound isn't here yet.
    el.playbackRate = rate;
    void el.play().catch(() => {});
  }

  function faster() {
    rate = RATES[(RATES.indexOf(rate) + 1) % RATES.length];
    el.playbackRate = rate;
    localStorage.setItem("rate", String(rate));
  }

  function seek(e: { currentTarget: HTMLInputElement }) {
    at = Number(e.currentTarget.value);
    if (ready) el.currentTime = at;
  }

  // Between two timeupdate events, four a second, the line would jump.
  $effect(() => {
    if (!wanted || !ready) return;
    let frame = requestAnimationFrame(function step() {
      at = el.currentTime;
      frame = requestAnimationFrame(step);
    });
    return () => cancelAnimationFrame(frame);
  });
  $effect(() => () => release?.());

  function onloadedmetadata() {
    ready = true;
    if (Number.isFinite(el.duration)) length = el.duration;
    el.playbackRate = rate; // loading has set it back
    if (at) el.currentTime = at; // chosen before there was anything to play
    if (wanted) void el.play().catch(() => (wanted = false));
  }
</script>

<div class="player">
  <button class="play" aria-label={wanted ? "Pause" : `Play ${f.name}`} onclick={toggle}><Icon name={wanted ? "pause" : "play"} /></button>
  <div class="track">
    {@render children?.()}
    <div class="wave">
      <svg viewBox="0 0 192 28" preserveAspectRatio="none" aria-hidden="true">
        <path d={path} />
        <path class="played" d={path} style:clip-path="inset(-2px {100 - (total ? (at / total) * 100 : 0)}% -2px -2px)" />
      </svg>
      <input type="range" min="0" max={total || 1} step="any" value={at} disabled={!total} oninput={seek} aria-label="Position" aria-valuetext="{formatDuration(at)} of {formatDuration(total)}" />
    </div>
    <div class="line">
      <span class="time">{failed ? "It can't be played here" : at || wanted ? `${formatDuration(Math.floor(at))} / ${formatDuration(total)}` : [total && formatDuration(total), note].filter(Boolean).join(" · ")}</span>
      {#if wanted || at || rate !== 1}<button class="rate" aria-label="Speed" onclick={faster}>{rate}×</button>{/if}
      {@render end?.()}
    </div>
  </div>
  <audio
    bind:this={el} preload="metadata" {onloadedmetadata}
    onpause={() => wanted && el.readyState > 2 && (wanted = false)}
    onended={() => ((wanted = false), (at = 0), (el.currentTime = 0))}
    onerror={() => setTimeout(() => el.error && ((failed = true), (wanted = ready = false)), 5000)}
  ></audio>
</div>

<style>
  .player { display: flex; align-items: center; gap: 10px; width: 300px; min-width: 100%; max-width: 100%; padding: 4px 0; }
  .play { flex: none; width: 46px; height: 46px; display: grid; place-items: center; border-radius: 50%; background: var(--marigold); color: var(--on-marigold); transition: scale 0.12s; }
  .play:active { scale: 0.93; }
  .track { flex: 1; min-width: 0; }
  .wave { position: relative; height: 28px; }
  svg { display: block; width: 100%; height: 100%; }
  path { fill: none; stroke: color-mix(in srgb, var(--quiet-on-note) 45%, transparent); stroke-width: 2.5px; stroke-linecap: round; vector-effect: non-scaling-stroke; }
  .played { stroke: var(--link); }
  /* The browser's own slider, invisible over the wave. */
  input { position: absolute; inset: -6px 0; width: 100%; height: 40px; margin: 0; opacity: 0; cursor: pointer; touch-action: pan-y; }
  input:disabled { cursor: default; }
  .wave:has(input:focus-visible) { outline: 2px solid var(--link); outline-offset: 2px; border-radius: 4px; }
  .line { display: flex; align-items: center; gap: 4px; min-height: 20px; font-size: 13px; color: var(--quiet-on-note); font-variant-numeric: tabular-nums; }
  .rate { margin: -6px 0; padding: 6px; font-weight: 600; }
</style>
