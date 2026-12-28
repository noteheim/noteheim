<script lang="ts">
  import { angle, cropped, dragged, fromPicture, isLabel, labelAt, NONE, paint, reach, render, toPicture, turned, type Box, type Edits, type Label, type Line } from "../lib/edit";
  import { renamed, toBlob } from "../lib/prepare";
  import { leave, ui } from "../lib/ui.svelte";
  import Icon, { type IconName } from "./Icon.svelte";

  /** Crop, turn, paint and write on a photo that waits in the text field. `done` gets the result, or null when nothing is changed. */
  let { file, edits, clear, done, close }: { file: File; edits: Edits; clear: boolean; done: (result: { file: File; edits: Edits } | null) => void; close: () => void } = $props();

  const COLORS = { Red: "#e5352d", Yellow: "#f6b21b", Green: "#2fa84f", Blue: "#2a7de1", Purple: "#8e44ad", Pink: "#ff6fa5", White: "#ffffff", Black: "#111517" };
  const TOOLS: [Tool, IconName, string][] = [["crop", "crop", "Crop"], ["brush", "brush", "Brush"], ["letters", "letters", "Text"]];
  type Tool = "crop" | "brush" | "letters";

  // svelte-ignore state_referenced_locally
  let e = $state.raw<Edits>(edits);
  let past = $state.raw<Edits[]>([]);
  let tool = $state<Tool>("crop");
  let color = $state(COLORS.Red);
  let thickness = $state({ brush: 25, letters: 30 });
  /** The text that is being written or moved. */
  let picked = $state(-1);
  let busy = $state(false);
  let failed = $state("");

  let dialog: HTMLDialogElement;
  let surface: HTMLCanvasElement;
  let field = $state<HTMLTextAreaElement>();
  let stage = $state.raw({ width: 0, height: 0 });
  let full = $state.raw<HTMLImageElement>();
  /** Small enough to be drawn again for every move of a finger. */
  let picture = $state.raw<CanvasImageSource>();
  const p = $derived({ width: full?.naturalWidth ?? 1, height: full?.naturalHeight ?? 1 });

  $effect(() => {
    const url = URL.createObjectURL(file);
    const img = new Image();
    img.src = url;
    img.decode().then(
      () => {
        const scale = 2048 / Math.max(img.naturalWidth, img.naturalHeight);
        full = img;
        if (scale >= 1) return void (picture = img);
        const c = document.createElement("canvas");
        c.width = Math.max(1, Math.round(img.naturalWidth * scale));
        c.height = Math.max(1, Math.round(img.naturalHeight * scale));
        c.getContext("2d")!.drawImage(img, 0, 0, c.width, c.height);
        picture = c;
      },
      () => (failed = "This photo can't be edited here."),
    );
    return () => URL.revokeObjectURL(url);
  });

  /* ---------- What is on the screen ---------- */

  const MARGIN = 22;
  const crop = $derived(cropped(p, e));
  /** All of the picture for the crop, and only what will be left of it for the rest. */
  const shown = $derived.by((): Box => {
    if (tool !== "crop") return crop;
    const [sin, cos] = [Math.abs(Math.sin(angle(e))), Math.abs(Math.cos(angle(e)))];
    const [w, h] = [p.width * cos + p.height * sin, p.width * sin + p.height * cos];
    return { x: -w / 2, y: -h / 2, w, h };
  });
  const scale = $derived(Math.max(0.001, Math.min((stage.width - 2 * MARGIN) / shown.w, (stage.height - 2 * MARGIN) / shown.h)));
  const left = $derived(stage.width / 2 - (shown.x + shown.w / 2) * scale);
  const top = $derived(stage.height / 2 - (shown.y + shown.h / 2) * scale);

  $effect(() => {
    const dots = devicePixelRatio;
    const { width, height } = stage;
    const [pic, now, box, k, x, y, all, frame] = [picture, e, crop, scale, left, top, tool === "crop", picked];
    if (!pic || !width) return;
    const next = requestAnimationFrame(() => {
      if (surface.width !== Math.round(width * dots)) surface.width = Math.round(width * dots);
      if (surface.height !== Math.round(height * dots)) surface.height = Math.round(height * dots);
      const ctx = surface.getContext("2d")!;
      ctx.setTransform(dots, 0, 0, dots, 0, 0);
      ctx.clearRect(0, 0, width, height);
      ctx.translate(x, y);
      ctx.scale(k, k);
      ctx.save();
      if (!all) {
        ctx.beginPath();
        ctx.rect(box.x, box.y, box.w, box.h);
        ctx.clip();
      }
      paint(ctx, pic, p, now);
      ctx.restore();
      if (all) {
        ctx.fillStyle = "rgb(11 14 15 / 0.62)";
        ctx.beginPath();
        ctx.rect(-x / k, -y / k, width / k, height / k);
        ctx.rect(box.x, box.y, box.w, box.h);
        ctx.fill("evenodd");
      }
      const label = now.items[frame];
      if (label && isLabel(label)) {
        const [w, h] = reach(label);
        const [a, b] = fromPicture(p, now, label.x, label.y);
        ctx.translate(a, b);
        ctx.rotate(label.angle + angle(now));
        ctx.scale(1 / k, 1 / k);
        ctx.setLineDash([5, 4]);
        for (const [style, line] of [["rgb(0 0 0 / 0.55)", 3], ["#fff", 1.5]] as const) {
          ctx.strokeStyle = style;
          ctx.lineWidth = line;
          ctx.strokeRect(-w * k - 8, -h * k - 4, 2 * w * k + 16, 2 * h * k + 8);
        }
      }
    });
    return () => cancelAnimationFrame(next);
  });

  function measure(el: HTMLElement) {
    const sizes = new ResizeObserver(() => (stage = { width: el.clientWidth, height: el.clientHeight }));
    sizes.observe(el);
    return () => sizes.disconnect();
  }

  /* ---------- Changes ---------- */

  let before: Edits | undefined;
  /** Until `settle`, all changes are one step of the undo. */
  function change(next: Partial<Edits>) {
    before ??= e;
    e = { ...e, ...next };
  }
  function settle() {
    if (before) past = [...past, before];
    before = undefined;
  }
  const once = (next: Partial<Edits>) => (change(next), settle());
  function undo() {
    settle();
    if (!past.length) return;
    e = past.at(-1)!;
    past = past.slice(0, -1);
    picked = -1;
  }

  const relabel = (now: Partial<Label>) => change({ items: e.items.with(picked, { ...(e.items[picked] as Label), ...now }) });
  /** An empty text can't be seen, so it isn't kept. */
  function drop() {
    settle();
    const label = e.items[picked];
    if (label && isLabel(label) && !label.text.trim()) e = { ...e, items: e.items.toSpliced(picked, 1) };
    picked = -1;
  }
  const largest = $derived(Math.max(crop.w, crop.h));
  const size = (of: "brush" | "letters") => largest * (of === "brush" ? 0.002 + thickness.brush / 1800 : 0.02 + thickness.letters / 600);

  function write(x: number, y: number, text = "") {
    const label: Label = { color, size: size("letters"), text, x, y, angle: -angle(e) };
    change({ items: [...e.items, label] });
    picked = e.items.length - 1;
  }
  function typed(text: string) {
    if (picked >= 0) return relabel({ text });
    const [x, y] = toPicture(p, e, crop.x + crop.w / 2, crop.y + crop.h / 2);
    write(x, y, text);
  }
  function paintWith(c: string) {
    color = c;
    if (picked >= 0) (relabel({ color }), settle());
  }

  /** Where in the picture somebody points. */
  function point(ev: PointerEvent) {
    const r = surface.getBoundingClientRect();
    return toPicture(p, e, (ev.clientX - r.left - left) / scale, (ev.clientY - r.top - top) / scale);
  }
  let finger = -1;
  /** From the finger to the middle of the text under it. */
  let hold: number[] | undefined;
  let tapped = false;

  function down(ev: PointerEvent) {
    if (finger >= 0 || ev.button || tool === "crop" || !picture) return;
    ev.preventDefault(); // the text field keeps the focus
    finger = ev.pointerId;
    surface.setPointerCapture(finger);
    const [x, y] = point(ev);
    if (tool === "brush") return change({ items: [...e.items, { color, size: size("brush"), points: [x, y] } satisfies Line] });
    const under = labelAt(e.items, x, y, 10 / scale);
    tapped = under < 0;
    if (tapped) return;
    const label = e.items[under] as Label;
    if (under !== picked) {
      const removed = picked >= 0 && picked < under && !(e.items[picked] as Label).text.trim();
      drop();
      picked = under - (removed ? 1 : 0);
    }
    color = label.color;
    hold = [label.x - x, label.y - y];
  }
  function move(ev: PointerEvent) {
    if (ev.pointerId !== finger) return;
    const line = e.items.at(-1);
    if (tool === "brush" && line && !isLabel(line)) {
      const more = ev.getCoalescedEvents?.() ?? [];
      change({ items: e.items.with(-1, { ...line, points: line.points.concat(...(more.length ? more : [ev]).map(point)) }) });
    } else if (hold) {
      const [x, y] = point(ev);
      relabel({ x: x + hold[0], y: y + hold[1] });
    }
  }
  function up(ev: PointerEvent) {
    if (ev.pointerId !== finger) return;
    finger = -1;
    if (tool === "letters" && ev.type === "pointerup") {
      if (tapped && picked >= 0) return (drop(), field?.blur());
      if (tapped) write(...(point(ev) as [number, number]));
      field?.focus(); // during the tap, or a phone doesn't show its keyboard
    }
    // A new text and its first words are one step.
    if (hold || tool === "brush") settle();
    hold = undefined;
  }

  const HANDLES: [number, number, string][] = [
    [0, 0, "Move the crop"], [0, -1, "Top edge"], [1, 0, "Right edge"], [0, 1, "Bottom edge"], [-1, 0, "Left edge"],
    [-1, -1, "Top left corner"], [1, -1, "Top right corner"], [1, 1, "Bottom right corner"], [-1, 1, "Bottom left corner"],
  ];
  const least = $derived(Math.min(40 / scale, crop.w, crop.h));
  let from: { box: Box; x: number; y: number } | undefined;
  function grab(ev: PointerEvent) {
    if (from || ev.button) return;
    (ev.currentTarget as Element).setPointerCapture(ev.pointerId);
    finger = ev.pointerId;
    from = { box: crop, x: ev.clientX, y: ev.clientY };
  }
  function pull(ev: PointerEvent, edges: [number, number]) {
    if (from && ev.pointerId === finger) change({ crop: dragged(p, e, from.box, edges, (ev.clientX - from.x) / scale, (ev.clientY - from.y) / scale, least) });
  }
  function release() {
    from = undefined;
    finger = -1;
    settle();
  }
  function nudge(ev: KeyboardEvent, edges: [number, number]) {
    const step = { ArrowLeft: [-8, 0], ArrowRight: [8, 0], ArrowUp: [0, -8], ArrowDown: [0, 8] }[ev.key];
    if (!step) return;
    ev.preventDefault();
    once({ crop: dragged(p, e, crop, edges, step[0] / scale, step[1] / scale, least) });
  }

  /* ---------- The end ---------- */

  async function finish() {
    drop();
    if (!full || busy) return;
    if (!e.turns && !e.tilt && !e.crop && !e.items.length) return done(null);
    busy = true;
    try {
      // From here on it's like a photo that was added this way.
      const type = clear ? "image/png" : "image/jpeg";
      done({ file: new File([await toBlob(render(full, p, e), type, 0.95)], renamed(file.name, type), { type }), edits: e });
    } catch {
      failed = "The photo couldn't be changed. There may not be enough memory.";
      busy = false;
    }
  }
  async function cancel() {
    if (busy) return;
    drop();
    if (!past.length || (await ui.ask("Discard the changes to this photo?", "Discard"))) close();
  }
  function onkeydown(ev: KeyboardEvent) {
    if ((ev.metaKey || ev.ctrlKey) && !ev.shiftKey && ev.key.toLowerCase() === "z" && ev.target !== field) {
      ev.preventDefault();
      undo();
    }
  }
  const show = (d: HTMLDialogElement) => ((dialog = d), d.showModal());
</script>

<dialog aria-label="Edit photo" {@attach show} out:leave|global {onkeydown} oncancel={(ev) => { if (ev.target !== dialog) return; ev.preventDefault(); if (picked >= 0) drop(); else void cancel(); }} onclose={close}>
  <div class="bar" data-tauri-drag-region="deep">
    <button class="word" onclick={cancel}>Cancel</button>
    <button class="icon-button" aria-label="Undo" title="Undo" disabled={!past.length} onclick={undo}><Icon name="undo" /></button>
    <button class={["word", "done", { busy }]} disabled={!picture || busy} onclick={finish}>Done</button>
  </div>
  <div class="stage" {@attach measure}>
    <canvas class={tool} bind:this={surface} onpointerdown={down} onpointermove={move} onpointerup={up} onpointercancel={up}></canvas>
    {#if tool === "crop" && picture}
      <div class="frame" style:left="{left + crop.x * scale}px" style:top="{top + crop.y * scale}px" style:width="{crop.w * scale}px" style:height="{crop.h * scale}px">
        {#each HANDLES as [x, y, label] (label)}
          <button
            aria-label={label}
            class={{ all: !x && !y, corner: x && y }}
            style:left="{(x + 1) * 50}%"
            style:top="{(y + 1) * 50}%"
            style:width={!x && !y ? "100%" : x ? undefined : "calc(100% - 44px)"}
            style:height={!x && !y ? "100%" : y ? undefined : "calc(100% - 44px)"}
            style:cursor={!x && !y ? "move" : !x ? "ns-resize" : !y ? "ew-resize" : x === y ? "nwse-resize" : "nesw-resize"}
            style:--x={x}
            style:--y={y}
            onpointerdown={grab}
            onpointermove={(ev) => pull(ev, [x, y])}
            onpointerup={release}
            onpointercancel={release}
            onkeydown={(ev) => nudge(ev, [x, y])}
          ></button>
        {/each}
      </div>
    {/if}
    {#if failed}<p role="alert">{failed}</p>{/if}
  </div>
  <div class="tools">
    <div class="options">
      {#if tool === "crop"}
        <button class="icon-button" aria-label="Rotate" title="Rotate" onclick={() => once(turned(e))}><Icon name="rotate" /></button>
        <input type="range" min="-45" max="45" step="0.5" aria-label="Straighten" value={e.tilt} oninput={(ev) => change({ tilt: +ev.currentTarget.value })} onchange={settle} />
        <output>{e.tilt}°</output>
        <button class="word" disabled={!e.turns && !e.tilt && !e.crop} onclick={() => once({ ...NONE, items: e.items })}>Reset</button>
      {:else}
        {#if tool === "letters"}
          <textarea bind:this={field} rows="1" placeholder={picked >= 0 ? "Write the text" : "Tap the photo to add text"} aria-label="Text" value={(e.items[picked] as Label | undefined)?.text ?? ""} oninput={(ev) => typed(ev.currentTarget.value)} onchange={settle}></textarea>
        {/if}
        <div class="colors" role="radiogroup" aria-label="Color">
          {#each Object.entries(COLORS) as [name, c] (c)}<button role="radio" aria-checked={color === c} aria-label={name} title={name} style:--c={c} onpointerdown={(ev) => ev.preventDefault()} onclick={() => paintWith(c)}></button>{/each}
        </div>
        {#if tool === "brush"}
          <input type="range" min="0" max="100" aria-label="Thickness" bind:value={thickness.brush} />
        {:else}
          <input type="range" min="0" max="100" aria-label="Size" bind:value={thickness.letters} oninput={() => picked >= 0 && relabel({ size: size("letters") })} onchange={settle} />
        {/if}
      {/if}
    </div>
    <div class="tabs">
      {#each TOOLS as [t, icon, name] (t)}
        <button aria-pressed={tool === t} onclick={() => (drop(), (tool = t))}><Icon name={icon} size={22} />{name}</button>
      {/each}
    </div>
  </div>
</dialog>

<style>
  dialog { color-scheme: dark; width: 100%; height: var(--height, 100%); max-width: none; max-height: none; margin: 0; padding: 0; border: 0; background: #0b0e0f; color: #fff; overflow: hidden; animation: appear 0.15s; user-select: none; -webkit-user-select: none; }
  dialog { display: flex; flex-direction: column; }
  .bar { flex: none; display: flex; align-items: center; justify-content: space-between; padding: max(4px, env(safe-area-inset-top)) 8px 4px; }
  .word { min-height: 44px; padding: 0 12px; border-radius: 10px; font-weight: 600; }
  .word:disabled, .icon-button:disabled { opacity: 0.35; cursor: default; }
  .done { color: var(--marigold); }
  .icon-button { color: #fff; }
  @media (hover: hover) { :is(.word, .icon-button):hover:enabled { background: rgb(255 255 255 / 0.12); color: #fff; } .done.done:hover:enabled { color: var(--marigold); } }
  .stage { position: relative; flex: 1; min-height: 0; overflow: hidden; }
  canvas { position: absolute; inset: 0; width: 100%; height: 100%; touch-action: none; }
  .brush { cursor: crosshair; }
  .letters { cursor: text; }
  .stage p { position: absolute; inset: auto 16px 16px; margin: 0; padding: 10px 14px; border-radius: 10px; background: #3b1d1b; color: #ffb4ab; text-align: center; }
  .frame { position: absolute; outline: 1.5px solid #fff; background: linear-gradient(#fff5, #fff5) 33.33% 0 / 1px 100% no-repeat, linear-gradient(#fff5, #fff5) 66.66% 0 / 1px 100% no-repeat, linear-gradient(#fff5, #fff5) 0 33.33% / 100% 1px no-repeat, linear-gradient(#fff5, #fff5) 0 66.66% / 100% 1px no-repeat; }
  .frame button { position: absolute; width: 44px; height: 44px; translate: -50% -50%; touch-action: none; }
  .corner::before { content: ""; position: absolute; left: 50%; top: 50%; width: 20px; height: 20px; border: solid #fff; border-width: calc((1 - var(--y)) * 2px) calc((1 + var(--x)) * 2px) calc((1 + var(--y)) * 2px) calc((1 - var(--x)) * 2px); translate: calc(-50% - var(--x) * 8px) calc(-50% - var(--y) * 8px); }
  .tools { flex: none; padding: 6px 12px max(8px, env(safe-area-inset-bottom)); background: #14191b; }
  .options { display: flex; flex-wrap: wrap; align-items: center; justify-content: center; gap: 8px 14px; min-height: 52px; max-width: 620px; margin: 0 auto; }
  input[type="range"] { flex: 1 1 120px; min-width: 0; max-width: 320px; height: 32px; accent-color: var(--marigold); }
  output { width: 3.2em; text-align: right; font-variant-numeric: tabular-nums; }
  textarea { flex: 1 0 100%; min-height: 40px; max-height: 96px; padding: 9px 12px; border: 0; border-radius: 10px; background: #252d30; resize: none; field-sizing: content; line-height: 22px; }
  textarea::placeholder { color: #98a5aa; }
  .colors { display: flex; }
  .colors button { width: 34px; height: 40px; display: grid; place-items: center; }
  .colors button::before { content: ""; width: 22px; height: 22px; border-radius: 50%; background: var(--c); box-shadow: inset 0 0 0 1px rgb(255 255 255 / 0.35); }
  .colors [aria-checked="true"]::before { outline: 2px solid #fff; outline-offset: 2px; }
  .tabs { display: flex; justify-content: center; gap: 4px; }
  .tabs button { display: grid; justify-items: center; gap: 2px; min-width: 84px; padding: 6px 10px; border-radius: 10px; color: #98a5aa; font-size: 13px; }
  .tabs [aria-pressed="true"] { color: var(--marigold); }
</style>
