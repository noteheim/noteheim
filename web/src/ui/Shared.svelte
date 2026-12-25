<script lang="ts">
  import { ApiError } from "../lib/api";
  import { formatSize, loadFile } from "../lib/media";
  import { openShare } from "../lib/share";
  import type { FileInfo } from "../lib/types";
  import Icon from "./Icon.svelte";

  /** The page behind a public link. Whoever opens it has no account and nothing of theirs is stored. */
  let { token }: { token: string } = $props();

  // ponytail: a preview needs the whole file in the browser's memory first. Decrypt in the service worker, like the app
  // does, if people share videos that are too long for that.
  const PREVIEW_LIMIT = 50 * 1024 * 1024;

  let f = $state.raw<FileInfo | null>(null);
  let report = $state("");
  let error = $state("");
  let retry = $state(false);
  let failed = $state("");
  let url = $state("");
  let part = $state<number | null>(null);
  /** This browser can't show it. */
  let broken = $state(false);

  // Someone else chose the type. Only these are shown, because they can't run a script. SVG could, in a new tab.
  const kind = $derived(f && /^(?:(image)\/(?!svg)|(video)\/|(audio)\/)/.exec(f.mime.toLowerCase())?.slice(1).find(Boolean));
  const gone = "This link doesn't work. It was revoked, or the file was deleted.";

  async function open() {
    error = "";
    const key = location.hash.slice(1);
    if (!/^[0-9a-f]{64}$/.test(key)) return void (error = "This link is not complete. Copy all of it, or ask for it again.");
    try {
      const shared = await openShare(token, key);
      f = shared.file;
      report = shared.report ?? "";
    } catch (e) {
      // Without an answer from our server it is a TypeError or a timeout. Anything else means the key doesn't fit.
      const unreachable = e instanceof TypeError || e instanceof DOMException || (e instanceof ApiError && e.status !== 404);
      retry = unreachable;
      error = unreachable ? "The server can't be reached." : e instanceof ApiError ? gone : "This link is not complete. Copy all of it, or ask for it again.";
      return;
    }
    document.title = f.name;
    if (kind && f.size <= PREVIEW_LIMIT) void load().catch(() => {});
  }
  void open();

  let loading: Promise<string> | undefined;
  /** The preview and the button use the same download. */
  const load = () =>
    (loading ??= (async () => {
      failed = "";
      part = 0;
      try {
        return (url = URL.createObjectURL(await loadFile(f!, (p) => (part = p), `/api/shares/${token}/file`)));
      } catch (e) {
        loading = undefined;
        failed = e instanceof ApiError && e.status === 404 ? gone : "The file couldn't be downloaded. Try again.";
        throw e;
      } finally {
        part = null;
      }
    })());

  async function save() {
    const a = document.createElement("a");
    try {
      a.href = await load();
    } catch {
      return; // the page says so
    }
    a.download = f!.name;
    a.click();
  }
</script>

<main>
  <div class="card">
    {#if f}
      {#if url && kind && !broken}
        {#if kind === "image"}<img class="preview" src={url} alt={f.name} onerror={() => (broken = true)} />
        {:else if kind === "video"}
          <!-- svelte-ignore a11y_media_has_caption -->
          <video class="preview" src={url} controls playsinline onerror={() => (broken = true)}></video>
        {:else}<audio src={url} controls onerror={() => (broken = true)}></audio>{/if}
      {/if}
      <div>
        <h1>{f.name}</h1>
        <p>{formatSize(f.size)}</p>
      </div>
      <button class="primary" onclick={save} disabled={part !== null}>
        <Icon name="download" size={20} />{part === null ? "Download" : `Downloading ${Math.floor(part * 100)}%`}
      </button>
      {#if failed}<p class="danger" role="alert">{failed}</p>{/if}
    {:else if error}
      <p role="alert">{error}</p>
      {#if retry}<button class="secondary" onclick={open}>Try again</button>{/if}
    {:else}
      <p>Loading…</p>
    {/if}
  </div>
  <footer><img src="/icon.svg" alt="" width="20" height="20" />Shared with Noteheim, end-to-end encrypted{#if report}<a href="mailto:{report}?subject=Report%20a%20file&body={encodeURIComponent(`${location.href}\n\nWhat is illegal about this file, and why:\n\nMy name (not needed if it's about sexual abuse of children):\n\nWhat I say here is true and complete as far as I know.\n`)}">Report this file</a>{/if}</footer>
</main>

<style>
  main { flex: 1; min-height: 0; display: flex; flex-direction: column; align-items: center; gap: 24px; overflow: auto; padding: 24px; background: var(--bar); }
  .card { width: min(100%, 720px); margin: auto; display: grid; gap: 16px; justify-items: center; text-align: center; }
  .card > * { max-width: 100%; }
  .preview { max-height: 65dvh; border-radius: 10px; object-fit: contain; }
  audio { width: 420px; }
  h1 { margin: 0; font-size: 20px; font-weight: 650; overflow-wrap: anywhere; }
  p { margin: 0; color: var(--quiet); }
  p.danger { color: var(--danger); }
  .primary { display: flex; align-items: center; gap: 8px; font-variant-numeric: tabular-nums; }
  footer { flex: none; display: flex; flex-wrap: wrap; justify-content: center; align-items: center; gap: 8px; font-size: 13px; color: var(--quiet); }
</style>
