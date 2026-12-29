<script lang="ts">
  import { untrack } from "svelte";
  import { isDesktop } from "../lib/api";
  import { loadFile, loadThumb, play, save } from "../lib/files";
  import { blur, forScreen, isVideo, transparent } from "../lib/media";
  import { invoke, shell } from "../lib/platform";
  import { store } from "../lib/store.svelte";
  import type { FileInfo } from "../lib/types";
  import { leave, move, slide, ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  let { files }: { files: FileInfo[] } = $props();

  /** The last one stays while this closes. */
  let last = ui.viewing!;
  const f = $derived((last = ui.viewing ?? last));
  const at = $derived(files.findIndex((x) => x.id === f.id));
  let zoomed = $state(false);

  function go(step: number) {
    const next = files[at + step];
    if (next && at >= 0) (ui.viewing = next), (zoomed = false);
  }
  const show = (d: HTMLDialogElement) => {
    d.showModal();
    if (isDesktop) cover(true);
    else untrack(() => fly(true));
  };

  /** In the desktop app the picture has the whole screen. The chat keeps its size under it, otherwise it would scroll elsewhere. */
  function cover(on: boolean) {
    if (on) chat.style.width ||= `${chat.offsetWidth}px`;
    if (on) chat.style.height ||= `${chat.offsetHeight}px`;
    void invoke("fullscreen", { on });
  }
  const chat = document.getElementById("app")!;
  /** Not when another one was opened before this one has faded. */
  const uncover = () => ui.viewing || (chat.style.width = chat.style.height = "");

  /** Where the picture is in the chat, if it can be seen there. */
  function origin() {
    const el = document.querySelector<HTMLElement>(`article [data-file="${CSS.escape(last.id)}"]`);
    const [box, room] = [el?.getBoundingClientRect(), el?.closest(".scroller")?.getBoundingClientRect()];
    return box && room && box.bottom > room.top && box.top < room.bottom ? { el: el!, box } : undefined;
  }
  /** The picture comes out of the chat, and goes back to its place there. */
  function fly(out: boolean) {
    const from = origin()?.box;
    const img = stage.querySelector("img");
    const room = stage.getBoundingClientRect();
    if (!from || !img || !room.width || zoomed) return;
    const fit = Math.min(1, room.width / last.width!, room.height / last.height!);
    const [width, height] = [last.width! * fit, last.height! * fit];
    // In the chat the edges can be cut off.
    const scale = Math.max(from.width / width, from.height / height);
    const [x, y] = [(width - from.width / scale) / 2, (height - from.height / scale) / 2];
    const small = {
      transform: `translate(${from.left + from.width / 2 - room.left - room.width / 2}px, ${from.top + from.height / 2 - room.top - room.height / 2}px) scale(${scale})`,
      clipPath: `inset(${y}px ${x}px round ${14 / scale}px)`,
    };
    const large = { transform: "none", clipPath: "inset(0 0 round 0)" };
    move(img, out ? [small, large] : [large, small], 220);
  }
  function land(dialog: HTMLDialogElement) {
    if (isDesktop) cover(false);
    else fly(false);
    const { duration } = leave(dialog);
    return { duration: duration && 220 };
  }

  /** As large as the picture, so that nothing moves when the picture takes its place. */
  const empty = (f: FileInfo) => `data:image/svg+xml,${encodeURIComponent(`<svg xmlns="http://www.w3.org/2000/svg" width="${f.width}" height="${f.height}"/>`)}`;

  /** The address of the original, while a smaller one is shown instead of it. */
  let original = "";
  /** Every pixel can be seen only when it's zoomed. It's decoded before it's shown, otherwise the page would wait for it. */
  async function zoom(img: HTMLImageElement) {
    if (original) {
      const whole = new Image();
      whole.src = original;
      original = "";
      await whole.decode().catch(() => {});
      if (!img.isConnected) return;
      img.src = whole.src;
    }
    zoomed = !zoomed;
  }

  /** The thumbnail is in the background until the original is here. */
  const picture = (f: FileInfo) => (img: HTMLImageElement) => {
    const urls: string[] = [];
    let gone = false;
    original = "";
    const use = (blob: Blob) => {
      if (gone) throw new Error("closed");
      urls.push(URL.createObjectURL(blob));
      return urls.at(-1)!;
    };
    const small = f.has_thumb ? loadThumb(f).then(use) : Promise.resolve(blur(f.thumbhash));
    let here = false;
    const seen = origin()?.el.querySelector("img")?.src;
    if (seen) img.style.backgroundImage = `url("${seen}"), var(--behind)`;
    small.then((url) => here || (img.style.backgroundImage = `url("${url}"), var(--behind)`), () => {});
    loadFile(f).then(async (b) => {
      // WebKit decodes and draws a big photo where the page runs. In a browser it can be pinched, so there it needs every pixel.
      const fitting = shell === "macos" ? await forScreen(f, b) : null;
      const whole = use(b);
      if (fitting) original = whole;
      img.src = fitting ? use(fitting) : whole;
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
    const dx = start ? e.changedTouches[0].clientX - start.clientX : 0;
    const dy = start ? e.changedTouches[0].clientY - start.clientY : 0;
    // It leaves from where the finger has let it go.
    if (!magnified() && dy > 90 && dy > 2 * Math.abs(dx)) return void (ui.viewing = null);
    stage.style.translate = "";
    if (!start || magnified()) return;
    const before = f;
    if (Math.abs(dx) > 60 && Math.abs(dx) > 2 * Math.abs(dy)) go(dx < 0 ? 1 : -1);
    if (f !== before) slide(stage, dx < 0 ? 80 : -80);
    else if (from) stage.animate([{ translate: from }, { translate: "0" }], { duration: 180, easing: "ease-out" });
  }
</script>

<dialog
  aria-label={f.name}
  {@attach show}
  out:land|global
  onoutroend={uncover}
  onclose={() => (ui.viewing = null)}
  onkeydown={(e) => (e.key === "ArrowLeft" ? go(-1) : e.key === "ArrowRight" && go(1))}
  ontouchstart={(e) => (start = e.touches.length === 1 ? e.touches[0] : undefined)}
  {ontouchmove}
  {ontouchend}
  ontouchcancel={() => (stage.style.translate = "")}
>
  <div class="bar">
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
        <img class={{ clear: transparent(f.thumbhash) }} src={empty(f)} alt={f.name} {@attach picture(f)} ondblclick={(e) => zoom(e.currentTarget)} />
      {/if}
    {/key}
  </div>
  {#if at > 0}<button class="icon-button side" style:left="8px" aria-label="Previous" onclick={() => go(-1)}><Icon name="back" /></button>{/if}
  {#if at >= 0 && at < files.length - 1}<button class="icon-button side next" style:right="8px" aria-label="Next" onclick={() => go(1)}><Icon name="back" /></button>{/if}
</dialog>

<style>
  dialog { width: 100%; height: 100%; max-width: none; max-height: none; margin: 0; padding: 0; border: 0; background: #0b0e0f; color: #fff; overflow: hidden; animation: appear 0.15s; }
  dialog { display: flex; flex-direction: column; }
  dialog:not([open]) { translate: none; transition-duration: 0.22s; }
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
