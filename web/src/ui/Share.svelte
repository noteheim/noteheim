<script lang="ts">
  import { ApiError, server } from "../lib/api";
  import { parsePlace } from "../lib/geo";
  import { copy } from "../lib/platform";
  import { createShare, idsOf, listShares, revokeShare, shareLink, type Shareable } from "../lib/share";
    import { ui } from "../lib/ui.svelte";

  let { of: f }: { of: Shareable } = $props();
  const place = $derived("body" in f ? parsePlace(f.body) : null);
  // svelte-ignore state_referenced_locally
  const ids = idsOf(f);

  /** Null when there is no link, undefined until the server says. */
  let token = $state<string | null>();
  let busy = $state(false);
  let failed = $state("");
  const host = new URL(server.url || location.origin).host;

  async function run(action: () => Promise<unknown>) {
    if (busy) return;
    busy = true;
    failed = "";
    try {
      await action();
    } catch (e) {
      failed = e instanceof ApiError ? e.message : "The server can't be reached.";
    }
    busy = false;
  }
  const load = () => run(async () => (token = (await listShares()).find((s) => (ids.file_id ? s.file_id === ids.file_id : !s.file_id && s.message_id === ids.message_id))?.token ?? null));
  void load();

  const copyLink = async () => (await copy(shareLink(f, token!)), ui.say("Copied"));
  async function revoke() {
    if (!(await ui.ask("Revoke this link? It stops working for everyone who has it.", "Revoke"))) return;
    await run(async () => (await revokeShare(ids), (token = null), ui.say("The link was revoked")));
  }

  const show = (d: HTMLDialogElement) => d.showModal();
</script>

<dialog aria-labelledby="share-title" {@attach show} onclose={() => (ui.sharing = null)} onpointerdown={(e) => e.target === e.currentTarget && e.currentTarget.close()}>
  <form method="dialog">
    <h1 id="share-title">Public link</h1>
    <p class="name">{"name" in f ? f.name : place?.live ? "Live location" : "Location"}</p>
    {#if token}
      <input class="field" readonly aria-label="Public link" value={shareLink(f, token)} onfocus={(e) => e.currentTarget.select()} />
      <p>Anyone with this link can {place?.live ? "follow this location without signing in, until it ends or you revoke it" : `open the ${place ? "location" : "file"} without signing in, until you revoke it`}.</p>
    {:else if token === null}
      <p>Anyone with the link will be able to {place?.live ? "follow this location until it ends," : `open this ${place ? "location" : "file"}`} without signing in. You can revoke it at any time.</p>
      {#if !server.cloud}<p>It will lead to <span class="host">{host}</span>, so they have to be able to reach that address.</p>{/if}
    {:else if !failed}
      <p class="late">Loading…</p>
    {/if}
    {#if failed}<p class="danger" role="alert">{failed}</p>{/if}
    <div class="buttons">
      {#if token}<button class="secondary danger" type="button" onclick={revoke} disabled={busy}>Revoke</button>{/if}
      <span></span>
      <button class="secondary">Close</button>
      {#if token}
        <button class="primary" type="button" onclick={copyLink}>Copy link</button>
      {:else if token === null}
        <button class="primary" type="button" onclick={() => run(async () => (token = await createShare(f)))} disabled={busy}>Create link</button>
      {:else if failed}
        <button class="primary" type="button" onclick={load}>Try again</button>
      {/if}
    </div>
  </form>
</dialog>

<style>
  dialog { width: min(100% - 32px, 440px); padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); }
  dialog::backdrop { background: rgb(10 14 16 / 0.5); }
  /* The padding is here, so that a click next to the text isn't mistaken for a click next to the dialog. */
  form { display: grid; gap: 12px; padding: 20px; }
  h1 { margin: 0; font-size: 20px; font-weight: 650; }
  p { margin: 0; font-size: 15px; color: var(--quiet); overflow-wrap: anywhere; }
  .name, .host { color: var(--ink); }
  p.danger { color: var(--danger); }
  .buttons { display: flex; align-items: center; gap: 10px; margin-top: 4px; }
  .buttons span { flex: 1; }
  .buttons button { min-height: 44px; }
</style>
