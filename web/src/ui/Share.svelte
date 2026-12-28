<script lang="ts">
  import { ApiError, server } from "../lib/api";
  import { parsePlace } from "../lib/geo";
  import { copy } from "../lib/platform";
  import { createLink, getLinks, revokeLink, type Kind, type Links } from "../lib/linked";
  import { parseList } from "../lib/list";
  import { ownPoll } from "../lib/ownpoll";
  import { parsePoll } from "../lib/poll";
  import { fitsLink, parseSnippet } from "../lib/snippet";
  import { createShare, idsOf, listShares, revokeShare, shareLink, type Shareable } from "../lib/share";
  import { store } from "../lib/store.svelte";
  import type { Message } from "../lib/types";
  import { ui } from "../lib/ui.svelte";

  let { of: f }: { of: Shareable } = $props();
  const place = $derived("body" in f ? parsePlace(f.body) : null);
  // svelte-ignore state_referenced_locally
  const ids = idsOf(f);

  /** A checklist has a link to look at it and another one to change it. */
  // svelte-ignore state_referenced_locally
  const list = "body" in f && !f.files.length ? parseList(f.body) : null;
  /** And a poll one to vote and another one with the results. Both are free, because whoever votes gets to know Noteheim. */
  // svelte-ignore state_referenced_locally
  const asked = "body" in f && !f.files.length ? parsePoll(f.body) : null;
  const poll = asked && ownPoll(ids.message_id, asked);
  /** A snippet has only the first one. */
  // svelte-ignore state_referenced_locally
  const snippet = "body" in f && !f.files.length ? parseSnippet(f.body) : null;
  // svelte-ignore state_referenced_locally
  const long = !!snippet && !fitsLink((f as Message).body);
  let copied = $state.raw<Links>();
  const links = $derived<Pick<Links, Kind> | undefined>(poll ? (poll.known ? { read: poll.state.read!, write: poll.state.write as string | null } : undefined) : copied);
  const kinds: [Kind, string, string][] = poll ? [
    ["write", "Link to vote", "Anyone with it can vote, without an account."],
    ["read", "Read-only link", "Anyone with it sees the results, and every vote right away."],
  ] : snippet ? [["read", "Read-only link", "Anyone with it can read the snippet without signing in. When you change it, they see the new text."]] : [
    ["read", "Read-only link", "Anyone with it sees the checklist, and every change right away."],
    ["write", "Link that can change it", "Anyone with it can also tick, add, edit and delete items. The rest of your notes stays out of reach."],
  ];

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
  const load = () => run(async () => {
    if (poll) {
      // It may have been made a moment ago.
      for (let i = 0; i < 100 && store.pending(ids.message_id); i++) await new Promise((r) => setTimeout(r, 100));
      if (store.pending(ids.message_id)) throw new TypeError("not sent yet");
      await poll.load();
    } else if (list || snippet) copied = await getLinks(ids.message_id);
    else token = (await listShares()).find((s) => (ids.file_id ? s.file_id === ids.file_id : !s.file_id && s.message_id === ids.message_id))?.token ?? null;
  });
  void load();

  const copyLink = async (t: string) => (await copy(shareLink(f, t)), ui.say("Copied"));
  const create = (kind: Kind) => {
    if (poll) return run(() => poll.link(kind));
    if (kind === "write" && store.me?.plan === "free") return (dialog.close(), (ui.plans = "lists"));
    // As the server has it, because that is what the version belongs to.
    return run(async () => (copied = await createLink(store.messages.find((m) => m.id === ids.message_id) ?? (f as Message), kind)));
  };
  async function revokeKind(kind: Kind) {
    if (!(await ui.ask(`Revoke this link? It stops working for everyone who has it.${kind === "read" ? "" : poll ? " All votes stay." : " What they have changed stays."}`, "Revoke"))) return;
    await run(async () => (poll ? await poll.unlink(kind) : (copied = await revokeLink(ids.message_id, kind)), ui.say("The link was revoked")));
  }
  async function revoke() {
    if (!(await ui.ask("Revoke this link? It stops working for everyone who has it.", "Revoke"))) return;
    await run(async () => (await revokeShare(ids), (token = null), ui.say("The link was revoked")));
  }

  let dialog: HTMLDialogElement;
  const show = (d: HTMLDialogElement) => ((dialog = d), d.showModal());
</script>

<dialog aria-labelledby="share-title" {@attach show} onclose={() => (ui.sharing = null)} onpointerdown={(e) => e.target === e.currentTarget && e.currentTarget.close()}>
  <form method="dialog">
    <h1 id="share-title">Public link{list || poll ? "s" : ""}</h1>
    {#if list || snippet || poll}
      <p class="name">{poll ? poll.state.question : list ? list.title || "Checklist" : snippet!.title || "Snippet"}</p>
      {#each links ? kinds : [] as [kind, title, text] (kind)}
        {const link = $derived(links![kind])}
        <section aria-labelledby="share-{kind}">
          <h2 id="share-{kind}">{title}</h2>
          <p>{!poll && kind === "write" && link && store.me?.plan === "free" ? "Without Plus it only shows the checklist." : text}</p>
          {#if link}
            <input class="field" readonly aria-label={title} value={shareLink(f, link)} onfocus={(e) => e.currentTarget.select()} />
            <div class="buttons">
              <button class="secondary danger" type="button" onclick={() => revokeKind(kind)} disabled={busy}>Revoke</button>
              <span></span>
              <button class="primary" type="button" onclick={() => copyLink(link)}>Copy link</button>
            </div>
          {:else}
            <button class="secondary" type="button" onclick={() => create(kind)} disabled={busy || long}>Create link</button>
          {/if}
        </section>
      {/each}
      {#if long}<p class="danger" role="status">This snippet is too long for a link. {links?.read ? "Whoever has it sees the last version that wasn't." : "About 380,000 characters fit into one."}</p>{/if}
      {#if !links && !failed}<p class="late">Loading…</p>{/if}
      {#if links && !server.cloud}<p>Links lead to <span class="host">{host}</span>, so people have to be able to reach that address.</p>{/if}
    {:else}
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
    {/if}
    {#if failed}<p class="danger" role="alert">{failed}</p>{/if}
    <div class="buttons">
      {#if token}<button class="secondary danger" type="button" onclick={revoke} disabled={busy}>Revoke</button>{/if}
      <span></span>
      <button class="secondary">Close</button>
      {#if token}
        <button class="primary" type="button" onclick={() => copyLink(token!)}>Copy link</button>
      {:else if token === null}
        <button class="primary" type="button" onclick={() => run(async () => (token = await createShare(f)))} disabled={busy}>Create link</button>
      {:else if failed && !links}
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
  section { display: grid; gap: 10px; padding-top: 14px; border-top: 1px solid var(--line); }
  h2 { margin: 0; font-size: 16px; font-weight: 600; }
  section h2 + p { margin-top: -8px; }
  section .buttons { margin-top: 0; }
  section > .secondary { justify-self: start; min-height: 44px; }
  .buttons { display: flex; align-items: center; gap: 10px; margin-top: 4px; }
  .buttons span { flex: 1; }
  .buttons button { min-height: 44px; }
</style>
