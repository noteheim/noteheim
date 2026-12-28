<script lang="ts">
  import { formatDuration, type Prepared } from "../lib/media";
  import { isTouch } from "../lib/platform";
  import { explain, Recording } from "../lib/record.svelte";
  import { bars, heights } from "../lib/wave";
  import { wrote } from "../lib/speech.svelte";
  import { send } from "../lib/outbox";
  import { fade, ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  /**
   * The microphone in the text field. Holding it records until it's let go, a tap records until the next one.
   * `keep` gets a memo that was interrupted.
   */
  let { recording = $bindable(false), keep }: { recording?: boolean; keep: (p: Prepared) => void } = $props();

  const TAP = 300;
  const CANCEL = 110;
  const LOCK = 80;
  const HINT = isTouch ? "Hold to record, or tap to record hands-free" : "Hold to record, or click to record hands-free";

  let mode = $state<"" | "hold" | "free">("");
  let r = $state.raw<Recording | null>(null);
  let x = $state(0);
  let y = $state(0);
  let from = { x: 0, y: 0, at: 0 };
  /** Changes when a microphone that is still being opened isn't wanted anymore. */
  let run = 0;
  /** It was held for so long that the browser asked for permission meanwhile. */
  let late = false;
  let pressed = false;

  $effect(() => void (recording = !!mode));

  async function start(how: "hold" | "free") {
    const mine = ++run;
    mode = how;
    x = y = 0;
    late = false;
    try {
      const opened = await Recording.start(() => mine === run && void interrupt());
      if (mine !== run || late) {
        opened.cancel();
        if (mine === run) (over(), ui.say(HINT));
        return;
      }
      r = opened;
      navigator.vibrate?.(15);
    } catch (e) {
      if (mine !== run) return;
      over();
      ui.say(explain(e), 8000);
    }
  }

  function over() {
    run++;
    r = null;
    mode = "";
    x = y = 0;
  }

  function cancel() {
    r?.cancel();
    over();
  }

  async function finish(use: (p: Prepared) => unknown = (p) => wrote(send("", [p]), [p])) {
    const done = r;
    over();
    if (!done) return;
    if (done.seconds < 0.5) return (done.cancel(), ui.say(HINT));
    use(await done.stop());
  }

  async function interrupt() {
    await finish(keep);
    ui.say("The recording has stopped. You can still send it.");
  }

  async function discard() {
    if (!r || r.seconds < 10) return cancel();
    const mine = run;
    const before = r.paused;
    r.pause(true);
    const sure = await ui.ask("Delete this recording?", "Delete");
    if (mine !== run) return;
    if (sure) cancel();
    else r.pause(before);
  }

  function onpointerdown(e: PointerEvent) {
    pressed = !mode && e.button === 0;
    if (!pressed) return;
    from = { x: e.clientX, y: e.clientY, at: e.timeStamp };
    (e.currentTarget as Element).setPointerCapture(e.pointerId);
    void start("hold");
  }
  function onpointermove(e: PointerEvent) {
    if (mode !== "hold") return;
    x = Math.min(0, e.clientX - from.x);
    y = Math.min(0, e.clientY - from.y);
    // Only one direction counts, the one it moved more to.
    if (x < y) y = 0;
    else x = 0;
    if (x < -CANCEL) {
      navigator.vibrate?.(30);
      cancel();
    } else if (y < -LOCK) lock();
  }
  function lock() {
    navigator.vibrate?.([10, 40, 10]);
    mode = "free";
    x = y = 0;
  }
  function onpointerup(e: PointerEvent) {
    if (mode !== "hold") return;
    // When it happened, not when a slow phone got to it.
    if (e.timeStamp - from.at < TAP) mode = "free";
    else if (r) void finish();
    else late = true;
  }
  function onclick() {
    // The end of the press that has started it.
    if (pressed) return void (pressed = false);
    if (mode === "free") void finish();
    else if (!mode) void start("free");
  }

  function onkeydown(e: KeyboardEvent) {
    if (e.key !== "Escape" || !mode || document.querySelector("dialog[open]")) return;
    e.stopPropagation();
    void discard();
  }
</script>

<svelte:window onkeydowncapture={onkeydown} onbeforeunload={(e) => r && e.preventDefault()} />
<!-- A phone gives the microphone only to the app on the screen. -->
<svelte:document onvisibilitychange={() => document.hidden && isTouch && (r ? void interrupt() : mode && cancel())} />

{#if mode}
  <div class="bar" out:fade>
    {#if mode === "free"}<button class="icon-button" aria-label="Delete recording" onclick={discard}><Icon name="trash" /></button>{/if}
    <span class={["dot", { still: !r || r.paused }]}></span>
    <time>{formatDuration(Math.floor(r?.seconds ?? 0))}</time>
    <span class="hidden" role="status">{r?.paused ? "Paused" : r ? "Recording" : ""}</span>
    {#if mode === "hold"}
      <span class="hint" style:translate="{x / 2}px" style:opacity={1 + x / CANCEL}><Icon name="back" size={16} />Slide to cancel</span>
    {:else}
      {const levels = $derived(r ? heights(r.levels.slice(-60), r.top) : [])}
      <svg viewBox="0 0 240 28" preserveAspectRatio="none" aria-hidden="true"><path d={bars([...Array(60 - levels.length).fill(0), ...levels])} /></svg>
      <button class="icon-button" aria-label={r?.paused ? "Continue recording" : "Pause recording"} disabled={!r} onclick={() => r!.pause(!r!.paused)}><Icon name={r?.paused ? "mic" : "pause"} /></button>
    {/if}
  </div>
{/if}
<div class="end" in:fade>
  {#if mode === "hold"}<div class="lock" style:translate="0 {y / 4}px" style:opacity={x ? 0 : 1}><Icon name="lock" size={20} /><Icon name="older" size={16} /></div>{/if}
  <!-- mousedown would move the focus and close the phone's keyboard -->
  <button
    class={["mic", mode]} aria-label={mode === "free" ? "Send recording" : "Record a voice memo"} title={mode ? null : HINT}
    style:translate="{x}px {y}px" style:--loud={mode === "hold" ? (r?.loud ?? 0) : 0}
    onmousedown={(e) => e.preventDefault()} oncontextmenu={(e) => e.preventDefault()}
    {onpointerdown} {onpointermove} {onpointerup} onpointercancel={() => mode === "hold" && lock()} {onclick}
  ><Icon name={mode === "free" ? "send" : "mic"} /></button>
</div>

<style>
  .bar { position: absolute; z-index: 2; inset: auto 50px 5px 6px; height: 44px; display: flex; align-items: center; gap: 10px; padding-left: 8px; overflow: hidden; animation: appear 0.12s; }
  .bar .icon-button:first-child { margin-left: -8px; }
  .dot { flex: none; width: 10px; height: 10px; border-radius: 50%; background: var(--danger); animation: blink 1.2s ease-in-out infinite alternate; }
  .still { animation: none; opacity: 0.4; }
  @keyframes blink { to { opacity: 0.3; } }
  time { flex: none; min-width: 40px; font-variant-numeric: tabular-nums; }
  .hint { flex: 1; display: flex; align-items: center; justify-content: center; gap: 6px; color: var(--quiet); white-space: nowrap; }
  svg:not(.hint svg, .icon-button svg) { flex: 1; min-width: 0; height: 28px; }
  path { fill: none; stroke: var(--quiet); stroke-width: 2px; stroke-linecap: round; vector-effect: non-scaling-stroke; }
  .hidden { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
  .end { position: relative; flex: none; }
  /* The finger stays on it: no scrolling, selecting or menu of the browser. */
  .mic { position: relative; z-index: 3; width: 44px; height: 44px; display: grid; place-items: center; border-radius: 50%; color: var(--quiet); touch-action: none; user-select: none; -webkit-user-select: none; -webkit-touch-callout: none; transition: background-color 0.12s, scale 0.12s; }
  .hold, .free { background: var(--marigold); color: var(--on-marigold); }
  .hold { scale: 1.45; box-shadow: 0 0 0 calc(var(--loud) * 14px) color-mix(in srgb, var(--marigold) 35%, transparent); transition: scale 0.12s, box-shadow 0.08s; }
  .lock { position: absolute; z-index: 2; left: calc(50% - 22px); bottom: 64px; width: 44px; height: 84px; display: flex; flex-direction: column; align-items: center; justify-content: space-evenly; border-radius: 22px; background: var(--bar); color: var(--quiet); box-shadow: 0 2px 10px rgb(0 0 0 / 0.25); animation: rise 0.18s; }
  @media (hover: hover) { .mic:not(.hold, .free):hover { background: var(--field); color: var(--ink); } }
</style>
