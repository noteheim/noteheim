<script module lang="ts">
  /** What it does, with `true` at the end when it can't be undone. */
  export type Item = [icon: IconName, text: string, run: () => unknown, danger?: boolean];
</script>

<script lang="ts">
  import { fade } from "../lib/ui.svelte";
  import Icon, { type IconName } from "./Icon.svelte";

  /** `up`: always above the point, because something is under it that has to stay visible, or a phone's keyboard. */
  let { items, x, y, up = false, close }: { items: Item[]; x: number; y: number; up?: boolean; close: () => void } = $props();

  let before: HTMLElement | null;
  /** Opens next to the pointer, moved as needed to stay on the screen. */
  function place(el: HTMLElement) {
    const { offsetWidth: width, offsetHeight: height } = el;
    const left = Math.max(8, Math.min(x, innerWidth - width - 8));
    const top = Math.max(8, up || y + height > innerHeight - 8 ? y - height : y);
    el.style.left = `${left}px`;
    el.style.top = `${top}px`;
    el.style.transformOrigin = `${x - left}px ${y - top}px`; // it grows out of the pointer
    before = document.activeElement as HTMLElement | null;
    el.querySelector("button")!.focus({ focusVisible: false } as FocusOptions);
  }
  /** The focus goes back before it has faded, because by then it could be somewhere else. */
  function away(el: HTMLElement) {
    if (before?.isConnected) before.focus();
    el.setAttribute("aria-hidden", "true");
    return fade(el);
  }

  function onkeydown(e: KeyboardEvent) {
    if (e.key === "Escape" || e.key === "Tab") return (e.preventDefault(), e.stopPropagation(), close());
    const step = { ArrowDown: 1, ArrowUp: -1 }[e.key];
    if (!step) return;
    e.preventDefault();
    const all = [...(e.currentTarget as HTMLElement).querySelectorAll("button")];
    all.at((all.indexOf(document.activeElement as HTMLButtonElement) + step) % all.length)!.focus();
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" out:away|global onpointerdown={(e) => e.target === e.currentTarget && (e.preventDefault(), close())} oncontextmenu={(e) => (e.preventDefault(), close())}>
  <div class="menu" role="menu" tabindex="-1" {onkeydown} {@attach place}>
    {#each items as [icon, text, run, danger]}
      <button role="menuitem" class={{ danger }} onclick={() => (close(), run())}><Icon name={icon} size={20} />{text}</button>
    {/each}
  </div>
</div>

<style>
  .backdrop { position: fixed; inset: 0; z-index: 10; }
  .menu { position: absolute; min-width: 190px; padding: 6px; border-radius: 12px; background: var(--bar); box-shadow: 0 4px 24px rgb(0 0 0 / 0.28); animation: pop 0.12s ease-out; }
  button { width: 100%; min-height: 40px; display: flex; align-items: center; gap: 12px; padding: 0 12px; border-radius: 8px; text-align: left; font-size: 15px; }
  button:hover, button:active, button:focus-visible { background: var(--field); outline: none; }
  .danger { color: var(--danger); }
  @media (pointer: coarse) { button { min-height: 46px; font-size: 16px; } }
</style>
