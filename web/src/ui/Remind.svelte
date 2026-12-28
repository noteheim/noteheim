<script lang="ts">
  import { askToNotify } from "../lib/platform";
  import { canPush } from "../lib/reminders";
  import { store } from "../lib/store.svelte";
  import { remind } from "../lib/outbox";
  import type { Message } from "../lib/types";
  import { ui } from "../lib/ui.svelte";

  let { message }: { message: Message } = $props();

  const HOUR = 3600_000;
  /** What the browser's field for a date and time understands. */
  const local = (t: number) => new Date(t - new Date(t).getTimezoneOffset() * 60_000).toISOString().slice(0, 16);
  const now = Date.now();
  const planned = $derived(message.remind_at && message.remind_at > now ? message.remind_at : null);
  // svelte-ignore state_referenced_locally
  let value = $state(local(planned ?? Math.ceil((now + HOUR / 2) / HOUR) * HOUR));

  const show = (d: HTMLDialogElement) => d.showModal();
  function onsubmit() {
    const at = new Date(value).getTime();
    if (Number.isNaN(at)) return;
    askToNotify();
    remind(message.id, at);
  }
</script>

<dialog aria-labelledby="remind" {@attach show} onclose={() => (ui.reminding = null)}>
  <form method="dialog" {onsubmit}>
    <label><span id="remind">Remind me</span> <input class="field" type="datetime-local" bind:value min={local(now)} required /></label>
    {#if canPush && !store.push}<p>Noteheim has to be open on this device to remind you. You can change that in Settings.</p>{/if}
    {#if planned}<button class="secondary danger" formnovalidate type="button" onclick={(e) => (remind(message.id, null), e.currentTarget.closest("dialog")!.close())}>Remove</button>{/if}
    <button class="secondary" type="button" onclick={(e) => e.currentTarget.closest("dialog")!.close()}>Cancel</button>
    <button class="primary">Save</button>
  </form>
</dialog>

<style>
  dialog { width: min(100% - 32px, 360px); padding: 20px; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); }
  dialog::backdrop { background: rgb(10 14 16 / 0.5); }
  form { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 10px; }
  label { width: 100%; display: grid; gap: 8px; font-weight: 600; }
  p { width: 100%; margin: 0; font-size: 14px; color: var(--quiet); }
  .field { display: grid; align-items: center; } /* WebKit puts the date at the top of a block */
  .danger { margin-right: auto; }
</style>
