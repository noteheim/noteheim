<script lang="ts">
  import { ApiError } from "../lib/api";
  import { buy, getAccount, getPlans, makeSpace, nextPlan, oldestFiles, setFull, waitingFiles, type Account, type Plans, type Space } from "../lib/cloud";
  import { sealedSize } from "../lib/crypto";
  import { formatSize, formatSpace } from "../lib/media";
  import { store } from "../lib/store.svelte";
  import { retryBig } from "../lib/outbox";
  import { months } from "../lib/text";
  import { fade, leave, smooth, ui } from "../lib/ui.svelte";
  import Icon, { type IconName } from "./Icon.svelte";

  /** The account's space is full and a file is waiting. Nothing is deleted without one of these buttons. */
  let dialog: HTMLDialogElement;
  let account = $state.raw<Account | null>(null);
  let space = $state.raw<Space | null>(null);
  let plans = $state.raw<Plans | null>(null);
  let failed = $state("");
  let busy = $state(false);

  const files = waitingFiles();
  const need = files.reduce((n, f) => n + sealedSize(f.size), 0);
  const what = files.length === 1 ? `${files[0].name} didn't fit. It's` : `${files.length} files didn't fit. They're`;
  const next = $derived(plans && !plans.soon && account ? nextPlan(plans, account.plan) : undefined);

  async function run(f: () => Promise<unknown>) {
    if (busy) return;
    busy = true;
    failed = "";
    try {
      await f();
    } catch (e) {
      failed = e instanceof ApiError ? e.message : "The server can't be reached.";
      // Something was added or deleted since the numbers were shown.
      if (e instanceof ApiError && e.status === 409) await load().catch(() => {});
    }
    busy = false;
  }
  const load = async () => {
    // The other ways work without the prices.
    void getPlans().then((p) => (plans = p), () => {});
    [account, space] = await Promise.all([getAccount(), oldestFiles(need)]);
  };
  void run(load);

  const finish = () => (retryBig(), dialog.close());
  const once = () => run(async () => (await makeSpace(need, space!), finish()));
  const always = () => run(async () => (await setFull("always"), finish()));
  const upgrade = () =>
    run(async () => {
      const done = await buy(next!.id);
      if (done) finish();
      else if (done === false) ui.say("Finish it on the page that has just opened", 8000);
    });

  // Paid in another window. sync.ts sends the files by itself.
  const before = store.me?.plan;
  $effect(() => void (store.me?.plan !== before && dialog.close()));

  const open = (d: HTMLDialogElement) => ((dialog = d), d.showModal());
</script>

{#snippet choice(icon: IconName, title: string, detail: string, run: () => void)}
  <button onclick={run} disabled={busy} aria-labelledby="{icon}-title" aria-describedby="{icon}-detail">
    <Icon name={icon} />
    <span><strong id="{icon}-title">{title}</strong><span id="{icon}-detail">{detail}</span></span>
  </button>
{/snippet}

<dialog aria-labelledby="full-title" {@attach open} {@attach smooth} out:leave|global onclose={() => (ui.full = false)}>
  <div class="content">
    {#if account && space}
      <h1 id="full-title">Your {formatSpace(account.space)} is full</h1>
      <p>{what} safe on this device until you decide.</p>
      {#if account.grace}<p>{account.plan === "free" ? "Your plan has ended." : "Your files don't fit into your new plan."} You can read and download everything until {new Date(account.grace).toLocaleDateString([], { dateStyle: "long" })}, then the oldest files are deleted.</p>{/if}
      {#if space.files}
        <div class="choices" in:fade>
          {@render choice("trash", `Delete the ${space.files === 1 ? "oldest file" : `${space.files} oldest files`}`, `From ${months(space.from, space.to)}, ${formatSize(space.bytes)}. Your notes stay, with small previews. The files can't be brought back.`, once)}
          {#if !account.grace}{@render choice("retry", "Always delete the oldest", "We won't ask again. You can change it in Settings.", always)}{/if}
        </div>
      {/if}
      {#if next}<div class="choices more" in:fade>{@render choice("home", next.button, `${next.space} for ${next.price}, and nothing has to go.`, upgrade)}</div>{/if}
    {:else}
      <h1 id="full-title">Your space is full</h1>
      {#if !failed}<p class="late">Loading…</p>{/if}
    {/if}
    {#if failed}<p class="danger" role="alert">{failed}</p>{/if}
    <div class="end">
      {#if failed && !account}<button class="secondary" onclick={() => run(load)} disabled={busy}>Try again</button>{/if}
      <button class="later" onclick={() => dialog.close()}>Not now</button>
    </div>
  </div>
</dialog>

<style>
  dialog { width: min(100% - 32px, 440px); padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); }
  .content { display: grid; gap: 14px; padding: 24px 20px 12px; }
  h1 { margin: 0; font-size: 24px; line-height: 1.15; font-weight: 700; letter-spacing: -0.02em; }
  p { margin: 0; color: var(--quiet); overflow-wrap: anywhere; }
  h1 + p { margin: -6px 0 6px; color: var(--ink); }
  p.danger { color: var(--danger); }
  /* One press anywhere on it decides, so all of it is the button. */
  .choices { border-radius: 14px; background: var(--field); overflow: hidden; }
  .choices button { width: 100%; display: flex; gap: 14px; padding: 14px 16px; text-align: left; }
  .choices button + button { border-top: 1px solid var(--line); }
  .choices button:focus-visible { outline-offset: -3px; }
  .choices button:active:enabled { opacity: 0.7; }
  .choices button:disabled { opacity: 0.5; cursor: default; }
  .choices button > :global(svg) { flex: none; color: var(--quiet); }
  .choices strong { display: block; font-weight: 600; }
  .choices span span { display: block; margin-top: 2px; font-size: 14px; color: var(--quiet); }
  .more { background: var(--marigold); color: var(--on-marigold); }
  .more button > :global(svg), .choices.more span span { color: inherit; }
  .end { display: flex; justify-content: center; gap: 10px; }
  .end button { min-height: 44px; }
  .later { padding: 0 18px; color: var(--quiet); }
  @media (hover: hover) {
    .choices:not(.more) button:hover:enabled { background: var(--line); }
    .later:hover { color: var(--ink); }
  }
</style>
