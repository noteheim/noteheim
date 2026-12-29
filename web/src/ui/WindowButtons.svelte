<script lang="ts">
  import { invoke } from "../lib/platform";

  // The mouse never gets here, see desktop/src/shell_windows.rs. The clicks come from screen readers.
  const press = (command: string) => void invoke(`plugin:window|${command}`, { label: "main" });

  /** Over everything, and again over each dialog that opens. */
  function onTop(el: HTMLElement) {
    el.showPopover();
    const opened = new MutationObserver(() => (el.hidePopover(), el.showPopover()));
    opened.observe(document, { subtree: true, attributeFilter: ["open"] });
    return () => opened.disconnect();
  }
</script>

<div class="window-buttons" popover="manual" {@attach onTop}>
  <button class="minimize" tabindex="-1" aria-label="Minimize" onclick={() => press("minimize")}><span>&#xE921;</span></button>
  <button class="maximize" tabindex="-1" aria-label="Maximize" onclick={() => press("toggle_maximize")}><span></span></button>
  <button class="close" tabindex="-1" aria-label="Close window" onclick={() => press("close")}><span>&#xE8BB;</span></button>
</div>

<style>
  .maximize span::before { content: "\E922"; }
  :global(.maximized) .maximize span::before { content: "\E923"; }
</style>
