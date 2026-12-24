<script lang="ts">
  import { shell } from "../lib/platform";
  import Icon from "./Icon.svelte";

  let { side }: { side: "left" | "right" } = $props();

  const names = { minimize: "Minimize", maximize: "Maximize", close: "Close window" };
  type Button = keyof typeof names;
  // Which ones, and where, is a setting of the desktop. macOS puts its own over the page.
  const layout: string = (window as any).__BUTTONS__ ?? ":close";
  const buttons = $derived(shell === "linux" ? (layout.split(":")[side === "left" ? 0 : 1] ?? "").split(",").filter((b): b is Button => b in names) : []);

  function press(b: Button) {
    const w = (window as any).__TAURI__.window.getCurrentWindow();
    void (b === "maximize" ? w.toggleMaximize() : w[b]());
  }
</script>

{#if buttons.length}
  <div class="window-controls {side}">
    {#each buttons as b (b)}<button aria-label={names[b]} onclick={() => press(b)}><Icon name={b} size={16} /></button>{/each}
  </div>
{/if}
