<script lang="ts">
  import { again, loadFile, loadThumb, play } from "../lib/files";
  import { blur, formatDuration, isVideo, movesAlone } from "../lib/media";
  import { store } from "../lib/store.svelte";
  import { localFile } from "../lib/outbox";
  import type { FileInfo } from "../lib/types";
  import { fade } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  let { file: f, crop, wide, onopen }: { file: FileInfo; crop: boolean; wide: boolean; onopen: () => void } = $props();

  const part = $derived(store.progress[f.id]);
  const ratio = $derived(Math.min(2.4, Math.max(0.6, f.width! / f.height!)));
  const width = $derived(Math.min(420, 460 * ratio, Math.max(220, f.width!)));

  // While it is being sent, the picture comes from this device. It stays the source afterwards, so nothing flickers.
  let src = $state("");
  let loaded = $state(false);
  const picture = async () => {
    const sending = store.outbox.some((o) => o.files.some((x) => x.id === f.id));
    const local = sending ? await localFile(f.id) : undefined;
    if (local) return local.thumb ?? (isVideo(f) ? null : local.file);
    return f.has_thumb ? loadThumb(f) : isVideo(f) ? null : loadFile(f);
  };
  /** Not before it comes near the screen. A hundred notes are drawn at once, and somebody may never scroll up to them. */
  const near = (el: HTMLElement) => {
    let gone = false;
    const screen = new IntersectionObserver((e) => {
      if (!e.at(-1)!.isIntersecting) return;
      screen.disconnect();
      picture().then((blob) => blob && !gone && (src = URL.createObjectURL(blob)), () => {}); // offline: the blurred preview stays
    }, { root: el.closest(".scroller"), rootMargin: "1000px" });
    screen.observe(el);
    return () => ((gone = true), screen.disconnect(), URL.revokeObjectURL(src));
  };

  /** It has started. Until then, or where a browser doesn't let it start by itself, it has the button to play. */
  let moving = $state(false);
  /** Loaded when it's seen for the first time, and only plays while it is. */
  const move = (el: HTMLVideoElement) => {
    let stop: (() => void) | undefined;
    let seen = false;
    const go = () => void (seen && el.play().catch(() => {}));
    el.oncanplay = () => el.paused && go();
    const screen = new IntersectionObserver((e) => {
      seen = e.at(-1)!.isIntersecting;
      if (!seen) return el.pause();
      if (stop) go();
      else stop = play(f, true)(el);
    });
    screen.observe(el);
    return () => (screen.disconnect(), stop?.());
  };
</script>

<button
  class={{ crop, wide }}
  data-file={f.id}
  {@attach near}
  aria-label="Open {f.name}"
  onclick={onopen}
  style:width={crop ? undefined : `${width}px`}
  style:aspect-ratio={crop ? (wide ? 2 : 1) : ratio}
  style:background-image={blur(f.thumbhash) && `url(${blur(f.thumbhash)})`}
>
  {#if src}<img class={{ loaded }} {src} onload={() => (loaded = true)} alt={f.name} decoding="async" draggable="false" />{/if}
  {#if movesAlone(f) && (f.silent || !crop) && !store.removed.has(f.id) && store.compressing !== f.id}<!-- svelte-ignore a11y_media_has_caption --><video class={{ loaded: moving }} {@attach move} {@attach again} onplaying={() => (moving = true)} muted playsinline disablepictureinpicture tabindex="-1"></video>{/if}
  {#if part !== undefined}
    <span class="center" style:--part={part} out:fade><span class="ring"></span></span>
  {:else if store.removed.has(f.id)}
    <span class="removed">Removed to make space</span>
  {:else if isVideo(f) && !moving}
    <span class="center"><Icon name="play" size={26} /></span>
  {/if}
  {#if store.compressing === f.id}<span class="duration">Compressing</span>
  {:else if f.duration && !(moving && f.silent)}<span class="duration">{formatDuration(f.duration)}{#if moving}<Icon name="muted" size={14} />{/if}</span>{/if}
</button>

<style>
  button { position: relative; display: block; min-width: 100%; max-width: 100%; overflow: hidden; background: var(--field) center/cover; }
  .wide { grid-column: span 2; }
  img, video { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; opacity: 0; transition: opacity 0.2s; }
  .loaded { opacity: 1; }
  .center { position: absolute; inset: 0; margin: auto; width: 50px; height: 50px; display: grid; place-items: center; border-radius: 50%; background: rgb(28 35 38 / 0.62); color: #fff; }
  .ring { transition: --part 0.3s; width: 38px; height: 38px; border-radius: 50%; background: conic-gradient(#fff calc(var(--part) * 360deg), rgb(255 255 255 / 0.25) 0); mask: radial-gradient(circle, transparent 15px, #000 16px); }
  .removed { position: absolute; left: 8px; right: 8px; top: 50%; translate: 0 -50%; width: fit-content; margin: auto; padding: 4px 10px; border-radius: 10px; background: rgb(28 35 38 / 0.72); color: #fff; font-size: 13px; text-align: center; }
  .duration { display: flex; align-items: center; gap: 4px; position: absolute; left: 8px; top: 8px; padding: 1px 7px; border-radius: 10px; background: rgb(28 35 38 / 0.62); color: #fff; font-size: 12px; }
</style>
