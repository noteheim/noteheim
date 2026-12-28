<script lang="ts">
  import { untrack } from "svelte";
  import { parseList } from "../lib/list";
  import { store } from "../lib/store.svelte";
  import { editList, remove, send } from "../lib/outbox";
  import { ui } from "../lib/ui.svelte";
  import Items from "./Items.svelte";

  /** The editor of a checklist, a new one or one from the chat. Everything is saved while it's open. */
  let { id: old, add }: { id?: string; add?: boolean } = $props();
  const opened = ui.list;
  let id = $state(untrack(() => old));
  const note = $derived(id && store.visible.find((m) => m.id === id));
  /** Stays when the note is gone, for the moment until the dialog is closed. */
  let body = $state(untrack(() => (note ? note.body : "")));
  $effect(() => {
    if (note) body = note.body;
    else if (id) (ui.say("This checklist was deleted"), dialog.close());
  });

  let dialog: HTMLDialogElement;
  let items: Items;
  function save(before: string, now: string) {
    if (id) editList(id, before, now);
    else if (now !== "- [ ] ") (id = send(now)), (body = now);
  }
  function onclose() {
    items.flush();
    // It was only opened, or everything was deleted again.
    if (!old && note && note.body === "- [ ] ") remove(note.id);
    if (ui.list === opened) ui.list = null; // the next one may be open already
  }
  const open = (d: HTMLDialogElement) => ((dialog = d), d.showModal());
</script>

<dialog aria-labelledby="list-title" {@attach open} {onclose} onpointerdown={(e) => e.target === dialog && dialog.close()}
  onkeydown={(e) => e.key === "Enter" && (e.ctrlKey || e.metaKey) && (e.preventDefault(), dialog.close())}>
  <header>
    <h1 id="list-title">Checklist</h1>
    <button class="secondary" onclick={() => dialog.close()}>Done</button>
  </header>
  <div class="page"><Items bind:this={items} {body} {save} start={add || !old || !parseList(body) ? "new" : "none"} /></div>
</dialog>

<style>
  dialog { --top: min(12dvh, 100px); width: min(100%, 460px); max-width: none; max-height: calc(100dvh - 2 * var(--top)); margin: var(--top) auto auto; padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); overflow: hidden; outline: none; }
  dialog[open] { display: flex; flex-direction: column; }
  dialog::backdrop { background: rgb(10 14 16 / 0.5); }
  header { flex: none; display: flex; align-items: center; padding: 10px 10px 2px 14px; }
  h1 { flex: 1; margin: 0; font-size: 14px; font-weight: 550; color: var(--quiet); }
  .page { flex: 1; display: flex; flex-direction: column; min-height: 120px; overflow: hidden auto; overscroll-behavior: contain; padding-bottom: 8px; }
  @media (max-width: 600px) {
    /* The visible part of the screen, without the keyboard. */
    dialog { width: 100%; height: var(--height, 100dvh); max-height: none; margin: 0; border-radius: 0; padding-top: env(safe-area-inset-top); }
  }
</style>
