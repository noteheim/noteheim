<script lang="ts">
  import { leave } from "../lib/ui.svelte";

  let { text, yes, danger, answer }: { text: string; yes: string; danger: boolean; answer: (ok: boolean) => void } = $props();

  const show = (d: HTMLDialogElement) => d.showModal();
</script>

<dialog role="alertdialog" aria-labelledby="ask" {@attach show} out:leave|global onclose={(e) => answer(e.currentTarget.returnValue === "yes")}>
  <form method="dialog">
    <p id="ask">{text}</p>
    <button class="secondary" value="">Cancel</button>
    <button class={["secondary", { danger }]} value="yes">{yes}</button>
  </form>
</dialog>

<style>
  dialog { width: min(100% - 32px, 360px); padding: 20px; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); }
  form { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 10px; }
  p { width: 100%; margin: 0 0 8px; white-space: pre-line; }
</style>
