<script lang="ts">
  import { again, play } from "../lib/files";
  import { blur, estimate, formatDuration, formatSize, type Prepared, type Shape } from "../lib/media";
  import { leave } from "../lib/ui.svelte";

  /** How much a video that waits in the text field is compressed. It plays as sharp as it will be. */
  let { p, url, file, shape, done, close }: { p: Prepared; url: string; file: File; shape: Shape | undefined; done: (shape?: Shape) => void; close: () => void } = $props();

  // svelte-ignore state_referenced_locally
  const stops: (Shape | undefined)[] = [...p.shapes!].reverse();
  /** The app plays these too, but WebKitGTK can freeze on them. */
  // svelte-ignore state_referenced_locally
  const converted = !!p.shapes![0].native;
  if (!converted) stops.push(undefined);
  // svelte-ignore state_referenced_locally
  let at = $state(stops.indexOf(shape));
  const to = $derived(stops[at]);
  const name = $derived(to ? `${to.short}p` : "Original");
  const width = $derived(to?.width ?? p.info.width!);
  const height = $derived(to?.height ?? p.info.height!);
  const long = $derived(formatSize(file.size));
  const short = $derived(to ? formatSize(Math.min(file.size, estimate(to, p.info.duration!))) : long);

  let dialog: HTMLDialogElement;
  const show = (d: HTMLDialogElement) => ((dialog = d), d.showModal());
  let playing = $state(false);

  let stage = $state({ width: 0, height: 0 });
  const measure = (e: HTMLElement) => {
    const observer = new ResizeObserver(([{ contentRect: r }]) => (stage = { width: r.width, height: r.height }));
    observer.observe(e);
    return () => observer.disconnect();
  };
  /**
   * How far a pixel of the chosen size is spread on the screen, beyond one of the original. Not drawn on a canvas in that
   * size, because WebKitGTK frees a frame of a video while it's still being drawn, and other pictures show up in it.
   */
  const soft = $derived.by(() => {
    const shown = Math.min(stage.width, (stage.height * p.info.width!) / p.info.height!);
    const sharp = Math.max(shown / p.info.width!, 1 / devicePixelRatio);
    return Math.sqrt(Math.max(0, (shown / width) ** 2 - sharp ** 2)) / 2;
  });
</script>

<dialog aria-label="Video quality" {@attach show} out:leave|global onclose={close} oncancel={(e) => e.target !== dialog && e.preventDefault()}>
  <div class="bar" data-tauri-drag-region="deep">
    <button class="word" onclick={() => dialog.close()}>Cancel</button>
    <button class="word done" onclick={() => done(to)}>Done</button>
  </div>
  <div class="stage" {@attach measure} style:filter={soft ? `blur(${soft}px)` : null}>
    <img src={url} alt="" style:background-image={blur(p.info.thumbhash) && `url(${blur(p.info.thumbhash)})`} />
    {#if !converted}<video class={{ playing }} {@attach play(p.info, true, async () => file)} {@attach again} onplaying={() => (playing = true)} autoplay muted playsinline disablepictureinpicture tabindex="-1"></video>{/if}
  </div>
  <div class="tools">
    <div class="ends"><span>Low quality</span><output>{name}</output><span>High quality</span></div>
    <div class="slider" style:--part={at / (stops.length - 1)}>
      <div class="line"></div>
      {#each stops as _, i}<i class={{ on: i <= at }} style:--at={i / (stops.length - 1)}></i>{/each}
      <!-- svelte-ignore a11y_autofocus -->
      <input type="range" min="0" max={stops.length - 1} step="1" autofocus aria-label="Quality" aria-valuetext={name} bind:value={at} onkeydown={(e) => e.key === "Enter" && done(to)} />
    </div>
    <p>{width} × {height}, {formatDuration(p.info.duration!)}, {short === long ? long : `about ${short} instead of ${long}`}</p>
  </div>
</dialog>

<style>
  dialog { color-scheme: dark; width: 100%; height: var(--height, 100%); max-width: none; max-height: none; margin: 0; padding: 0; border: 0; background: #0b0e0f; color: #fff; overflow: hidden; animation: appear 0.15s; user-select: none; -webkit-user-select: none; }
  dialog { display: flex; flex-direction: column; }
  .bar { flex: none; display: flex; justify-content: space-between; padding: max(4px, env(safe-area-inset-top)) 8px 4px; }
  .word { min-height: 44px; padding: 0 12px; border-radius: 10px; font-weight: 600; }
  .done { color: var(--marigold); }
  @media (hover: hover) { .word:hover { background: rgb(255 255 255 / 0.12); } }
  .stage { position: relative; flex: 1; min-height: 0; }
  .stage > * { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: contain; }
  .stage img { background: center / contain no-repeat; }
  video:not(.playing) { visibility: hidden; }
  .tools { flex: none; width: 100%; max-width: 560px; margin: 0 auto; padding: 14px 20px max(16px, env(safe-area-inset-bottom)); }
  .ends { display: grid; grid-template-columns: 1fr auto 1fr; align-items: baseline; color: #98a5aa; font-size: 13px; }
  .ends :last-child { text-align: right; }
  output { color: #fff; font-size: 20px; font-weight: 650; }
  /* The middle of the thumb is on a dot, so the line begins half a thumb from the edge. */
  .slider { position: relative; height: 44px; }
  .line, i { position: absolute; top: 50%; translate: 0 -50%; }
  .line { inset-inline: 12px; height: 3px; background: linear-gradient(90deg, var(--marigold) calc(var(--part) * 100%), #3a4448 0); }
  i { left: calc(12px + (100% - 24px) * var(--at)); width: 11px; height: 11px; border-radius: 50%; background: #3a4448; translate: -50% -50%; }
  .on { background: var(--marigold); }
  input { position: absolute; inset: 0; width: 100%; height: 100%; margin: 0; appearance: none; background: none; cursor: pointer; }
  input::-webkit-slider-thumb { appearance: none; width: 24px; height: 24px; border: 0; border-radius: 50%; background: var(--marigold); }
  input::-moz-range-thumb { width: 24px; height: 24px; border: 0; border-radius: 50%; background: var(--marigold); }
  .slider input:focus-visible { outline: none; }
  .slider input:focus-visible::-webkit-slider-thumb { outline: 2px solid #fff; outline-offset: 2px; }
  .slider input:focus-visible::-moz-range-thumb { outline: 2px solid #fff; outline-offset: 2px; }
  .tools p { margin: 0; text-align: center; color: #98a5aa; font-size: 14px; font-variant-numeric: tabular-nums; }
</style>
