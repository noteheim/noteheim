<script lang="ts">
  import { blur, isVideo, loadFile, loadThumb, transparent } from "../lib/media";
  import { play, save } from "../lib/platform";
  import { store } from "../lib/store.svelte";
  import type { FileInfo } from "../lib/types";
  import { slide, ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  let { files }: { files: FileInfo[] } = $props();

  const f = $derived(ui.viewing!);
  const at = $derived(files.findIndex((x) => x.id === f.id));
  let zoomed = $state(false);

  function go(step: number) {
    const next = files[at + step];
    if (next && at >= 0) (ui.viewing = next), (zoomed = false);
  }
  const show = (d: HTMLDialogElement) => d.showModal();

  /** As large as the picture, so that nothing moves when the picture takes its place. */
  const empty = (f: FileInfo) => `data:image/svg+xml,${encodeURIComponent(`<svg xmlns="http://www.w3.org/2000/svg" width="${f.width}" height="${f.height}"/>`)}`;

  /** The thumbnail is in the background until the original is here. */
  const picture = (f: FileInfo) => (img: HTMLImageElement) => {
    const urls: string[] = [];
    let gone = false;
    const use = (blob: Blob) => {
      if (gone) throw new Error("closed");
      urls.push(URL.createObjectURL(blob));
      return urls.at(-1)!;
    };
    const small = f.has_thumb ? loadThumb(f).then(use) : Promise.resolve(blur(f.thumbhash));
    let here = false;
    small.then((url) => here || (img.style.backgroundImage = `url("${url}"), var(--behind)`), () => {});
    loadFile(f).then(async (b) => {
      img.src = use(b);
      await img.decode();
      // It could be seen through a transparent picture.
      here = true;
      img.style.backgroundImage = "";
    }).catch(() => {});
    // Not every browser can show every format, HEIC for example. The thumbnail always works.
    img.onerror = () => f.has_thumb && void small.then((url) => (img.src = url), () => {});
    return () => ((gone = true), urls.forEach((u) => URL.revokeObjectURL(u)));
  };

  let stage: HTMLElement;
  let start: Touch | undefined;
  const magnified = () => zoomed || (window.visualViewport?.scale ?? 1) > 1.05;
  /** The picture follows the finger, to the sides or down. A video doesn't, the finger may be on its controls. */
  function ontouchmove(e: TouchEvent) {
    if (e.touches.length > 1) start = undefined;
    if (!start || magnified()) return void (stage.style.translate = "");
    if (isVideo(f)) return;
    const dx = e.touches[0].clientX - start.clientX;
    const dy = e.touches[0].clientY - start.clientY;
    const last = at < 0 || !files[at + (dx < 0 ? 1 : -1)];
    stage.style.translate = Math.abs(dx) > Math.abs(dy) ? `${last ? dx / 4 : dx}px` : `0 ${Math.max(0, dy)}px`;
  }
  function ontouchend(e: TouchEvent) {
    const from = stage.style.translate;
    stage.style.translate = "";
    if (!start || magnified()) return;
    const dx = e.changedTouches[0].clientX - start.clientX;
    const dy = e.changedTouches[0].clientY - start.clientY;
    const before = f;
    if (Math.abs(dx) > 60 && Math.abs(dx) > 2 * Math.abs(dy)) go(dx < 0 ? 1 : -1);
    else if (dy > 90 && dy > 2 * Math.abs(dx)) return void (ui.viewing = null);
    if (f !== before) slide(stage, dx < 0 ? 80 : -80);
    else if (from) stage.animate([{ translate: from }, { translate: "0" }], { duration: 180, easing: "ease-out" });
  }
</script>

<dialog
  aria-label={f.name}
  {@attach show}
  onclose={() => (ui.viewing = null)}
  onkeydown={(e) => (e.key === "ArrowLeft" ? go(-1) : e.key === "ArrowRight" && go(1))}
  ontouchstart={(e) => (start = e.touches.length === 1 ? e.touches[0] : undefined)}
  {ontouchmove}
  {ontouchend}
  ontouchcancel={() => (stage.style.translate = "")}
>
  <div class="bar" data-tauri-drag-region="deep">
    <span>{f.name}{#if store.removed.has(f.id)}<small>Removed to make space, this is only its preview</small>{/if}</span>
    <button class="icon-button" aria-label="Save file" onclick={() => save(f)}><Icon name="download" /></button>
    <button class="icon-button" aria-label="Close" onclick={() => (ui.viewing = null)}><Icon name="close" /></button>
  </div>
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div bind:this={stage} class={["stage", { zoomed }]} onclick={(e) => e.target === e.currentTarget && (ui.viewing = null)}>
    {#key f.id}
      {#if isVideo(f)}
        <!-- svelte-ignore a11y_media_has_caption, a11y_autoplay -->
        <video {@attach play(f)} poster={blur(f.thumbhash) || undefined} loop={f.silent} controls autoplay playsinline></video>
      {:else}
        <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
        <img class={{ clear: transparent(f.thumbhash) }} src={empty(f)} alt={f.name} {@attach picture(f)} ondblclick={() => (zoomed = !zoomed)} />
      {/if}
    {/key}
  </div>
  {#if at > 0}<button class="icon-button side" style:left="8px" aria-label="Previous" onclick={() => go(-1)}><Icon name="back" /></button>{/if}
  {#if at >= 0 && at < files.length - 1}<button class="icon-button side next" style:right="8px" aria-label="Next" onclick={() => go(1)}><Icon name="back" /></button>{/if}
</dialog>

<style>
  dialog { width: 100%; height: 100%; max-width: none; max-height: none; margin: 0; padding: 0; border: 0; background: #0b0e0f; color: #fff; overflow: hidden; animation: appear 0.15s; }
  dialog[open] { display: flex; flex-direction: column; }
  .bar { flex: none; display: flex; align-items: center; padding: env(safe-area-inset-top) 6px 0 16px; }
  .bar span { flex: 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-size: 15px; }
  small { display: block; font-size: 13px; opacity: 0.75; overflow: hidden; text-overflow: ellipsis; }
  .icon-button { color: #fff; }
  .icon-button:hover { background: rgb(255 255 255 / 0.15); color: #fff; }
  .stage { flex: 1; min-height: 0; display: flex; padding-bottom: env(safe-area-inset-bottom); }
  .stage.zoomed { overflow: auto; }
  img, video { margin: auto; max-width: 100%; max-height: 100%; object-fit: contain; }
  img { --behind: none; width: auto; height: auto; background: none, var(--behind); background-size: cover, 22px 22px; cursor: zoom-in; }
  /* Something black can be seen on it, and something white too. */
  .clear { --behind: repeating-conic-gradient(#9aa4a8 0 25%, #8a9498 0 50%); }
  .zoomed img { max-width: none; max-height: none; cursor: zoom-out; }
  video { width: 100%; height: 100%; }
  .side { position: absolute; top: 50%; translate: 0 -50%; background: rgb(28 35 38 / 0.6); }
  .next { rotate: 180deg; }
  @media (pointer: coarse) { .side { display: none; } }
</style>
