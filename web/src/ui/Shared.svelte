<script lang="ts">
  import type { Snippet } from "svelte";
  import { api, ApiError, CLOUD, SITE, toError } from "../lib/api";
  import { blur, forSaving, formatSize, movesAlone } from "../lib/media";
  import { isLive, openPosition, parsePlace, type Place as At } from "../lib/geo";
  import { Notes, openFile } from "../lib/crypto";
  import type { Guest, Shared } from "../lib/guest.svelte";
  import { lines, parseList } from "../lib/list";
  import type { VisitedPoll } from "../lib/polls.svelte";
  import { fileName, parseSnippet } from "../lib/snippet";
  import { copy, download, saveText } from "../lib/platform";
  import { followShare, openShare } from "../lib/share";
  import type { FileInfo } from "../lib/types";
  import Audio from "./Audio.svelte";
  import Checks from "./Checks.svelte";
  import Icon from "./Icon.svelte";
  import Items from "./Items.svelte";
  import Place from "./Place.svelte";
  import Poll from "./Poll.svelte";

  /** The page behind a public link. Whoever opens it has no account and nothing of theirs is stored. */
  let { token }: { token: string } = $props();

  // ponytail: a preview needs the whole file in the browser's memory first. Decrypt in the service worker, like the app
  // does, if people share videos that are too long for that.
  const PREVIEW_LIMIT = 50 * 1024 * 1024;

  /** The rest of the page is about Noteheim. On a server of your own it is only a picture and a friendly line at the bottom. */
  const cloud = location.origin === CLOUD;
  if (cloud) {
    // The website's font and its pictures are next to the app only in the cloud, see scripts/build.ts in noteheim-cloud.
    document.fonts.add(new FontFace("Familjen Grotesk", "url(/familjen-grotesk.woff2)", { weight: "400 700", display: "swap" }));
    for (const m of document.querySelectorAll<HTMLMetaElement>('meta[name="theme-color"]')) m.content = "#f6b21b";
  }

  let f = $state.raw<FileInfo | null>(null);
  let place = $state.raw<At | null>(null);
  let guest = $state.raw<Guest | null>(null);
  let poll = $state.raw<VisitedPoll | null>(null);
  let items = $state<Items>();
  /** Read-only. An older app may have made something else of it. */
  const snippet = $derived(guest && parseSnippet(guest.body));
  const list = $derived(guest && lines(guest.body));
  const what = $derived(place ? "location" : snippet ? "snippet" : guest ? "checklist" : poll ? "poll" : "file");
  /** What the server has instead of the name. */
  let sealed = $state("");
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
  /** Its place is there before the file is. */
  const preview = $derived(!!f && !!kind && !broken && (!!url || f.size <= PREVIEW_LIMIT));
  const sized = $derived(preview && f?.width && f.height ? `aspect-ratio: ${f.width} / ${f.height}; --ratio: ${f.width / f.height}; --width: ${f.width}px` : "");
  const gone = "This link doesn't work. It was revoked or has ended, or what it led to was deleted.";

  async function open() {
    error = "";
    const key = location.hash.slice(1);
    if (!/^[0-9a-f]{64}$/.test(key)) return void (error = "This link is not complete. Copy all of it, or ask for it again.");
    try {
      const shared = await openShare(token, key);
      f = shared.file ?? null;
      place = parsePlace(shared.body);
      guest = shared.guest ?? null;
      poll = shared.poll ?? null;
      if (!f && !place && !guest && !poll) throw new Error("not a file and not a place");
      sealed = shared.data;
      report = shared.report ?? "";
    } catch (e) {
      // Without an answer from our server it is a TypeError or a timeout. Anything else means the key doesn't fit.
      const unreachable = e instanceof TypeError || e instanceof DOMException || (e instanceof ApiError && e.status !== 404);
      retry = unreachable;
      error = e instanceof ApiError && e.status === 429 ? e.message : unreachable ? "The server can't be reached." : e instanceof ApiError ? gone : "This link is not complete. Copy all of it, or ask for it again.";
      return;
    }
    if (snippet) {
      document.title = snippet.title || "Snippet";
      let last = Date.now();
      // Most people read it once, so nothing stays open for it. Whoever comes back later sees what it says now.
      document.addEventListener("visibilitychange", () => {
        if (document.hidden || Date.now() - last < 30_000) return;
        last = Date.now();
        void api<Shared>("GET", `/api/shared/${token}`).then((s) => guest!.got(s), (e) => (guest!.over ||= e instanceof ApiError && e.status === 404));
      });
      return;
    }
    if (guest) {
      document.title = parseList(guest.body)?.title || "Checklist";
      return visible(() => followShare(token, "ping", ({ list }) => list && guest!.got(list), () => (guest!.over = true)));
    }
    if (poll) {
      const p = poll;
      document.title = p.state.question;
      return visible(() => followShare(token, "ping", ({ poll }) => poll && p.got(poll), () => (p.gone = true), p.voter));
    }
    document.title = f?.name ?? (place!.live ? "Live location" : "Location");
    if (place?.live) follow(new Notes(key));
    if (f && kind && f.size <= PREVIEW_LIMIT) void load().catch(() => {});
  }
  void open();

  const over = () => ((place = null), (retry = false), (error = "The live location has ended."));
  /** Only while the page is on the screen, because a device sends its position for as long as somebody looks. */
  function visible(start: () => (() => void) | undefined) {
    let stop: (() => void) | undefined;
    const update = () => (stop?.(), (stop = document.hidden ? undefined : start()));
    document.addEventListener("visibilitychange", update);
    update();
  }
  function follow(notes: Notes) {
    let stop: (() => void) | undefined;
    visible(() => {
      if (!place) return;
      return (stop = followShare(token, "watch", ({ live }) => {
        place = openPosition(notes, live!, place) ?? place;
        if (place && !isLive(place)) (stop?.(), over());
      }, over));
    });
    setInterval(() => place && !isLive(place) && (stop?.(), over()), 5000);
  }

  let loading: Promise<Blob> | undefined;
  /** The preview and the button use the same download. */
  const load = () =>
    (loading ??= (async () => {
      failed = "";
      part = 0;
      try {
        const res = await fetch(`/api/shared/${token}/file`);
        if (!res.ok) throw await toError(res);
        const file = await openFile(f!.key, f!.size, f!.mime, res.body!, (p) => (part = p));
        if (kind === "audio" && !f!.waveform && file.size <= PREVIEW_LIMIT) void import("../lib/measure").then(({ measure }) => measure(file)).then((found) => (f = { ...f!, ...found }));
        url = URL.createObjectURL(file);
        return file;
      } catch (e) {
        loading = undefined;
        failed = e instanceof ApiError && e.status === 404 ? gone : "The file couldn't be downloaded. Try again.";
        throw e;
      } finally {
        part = null;
      }
    })());

  /** The title is only there if it has one. */
  const whole = () => (snippet!.title ? guest!.body : snippet!.text);
  let copied = $state(false);
  async function copyText() {
    await copy(whole());
    copied = true;
    setTimeout(() => (copied = false), 1500);
  }

  async function save() {
    // If it can't be downloaded, the page says so.
    await load().then(async (whole) => {
      const { name, file } = await forSaving(f!, whole);
      download(name, file);
    }, () => {});
  }
</script>

{#snippet picture()}<img src={url} alt={f!.name} onerror={() => (broken = true)} />{/snippet}
<!-- svelte-ignore a11y_media_has_caption -->
{#snippet video()}<video src={url} controls playsinline loop={f!.silent} muted={f!.silent} autoplay={f!.silent && movesAlone(f!)} onerror={() => (broken = true)}></video>{/snippet}
{#snippet frame(media: Snippet)}
  <div class="preview" style:background-image={blur(f!.thumbhash) && `url("${blur(f!.thumbhash)}")`}><div class={{ sized }} style={sized}>{#if url}{@render media()}{/if}</div></div>
{/snippet}

<svelte:window onbeforeunload={(e) => (items?.flush(), guest?.waiting && !guest.over && e.preventDefault())} />

<main class={{ cloud }}>
  {#if cloud}
    <header><a class="logo" href={SITE}><img src="/mark.svg" alt="" width="34" height="34" />Noteheim</a><a href="/">Create free account</a></header>
  {/if}
  <section class="stage">
    <div class={["note", { media: preview && kind !== "audio", sheet: guest, text: snippet && !guest?.over, poll }]}>
      {#if f}
        {#if preview && kind === "image"}
          {@render frame(picture)}
        {:else if preview && kind === "video"}
          {@render frame(video)}
        {/if}
        <div class="file">
          {#if preview && kind === "audio" && url}
            <div class="sound"><Audio file={f} load={(el) => ((el.src = url), () => el.removeAttribute("src"))} note={formatSize(f.size)}><h1>{f.name}</h1></Audio></div>
          {:else}
          {#if !preview || kind === "audio"}<span class="badge" aria-hidden="true">{f.name.split(".").at(-1)!.slice(0, 4).toLowerCase()}</span>{/if}
          <div class="meta"><h1>{f.name}</h1><p>{formatSize(f.size)}</p></div>
          {/if}
          <button class="primary" onclick={save} disabled={part !== null}>
            <Icon name="download" size={20} />{part === null ? "Download" : `Downloading ${Math.floor(part * 100)}%`}
          </button>
        </div>
        {#if failed}<p class="danger" role="alert">{failed}</p>{/if}
      {:else if place}
        <div class="place"><Place {place} always waiting={!!place.live} /></div>
      {:else if guest && list}
        {#if guest.over && !guest.waiting}
          <p class="error" role="alert">{gone}</p>
        {:else if snippet}
          <article>
            {#if snippet.title}<h1>{snippet.title}</h1>{/if}
            {#await import("./Markdown.svelte")}<p class="plain">{snippet.text.slice(0, 3000)}</p>{:then { default: Markdown }}<Markdown text={snippet.text} />{/await}
          </article>
          <div class="file">
            <button class="primary" onclick={copyText}><Icon name={copied ? "check" : "copy"} size={20} />{copied ? "Copied" : "Copy"}</button>
            <button class="secondary" onclick={() => saveText(fileName(snippet!.title), whole())}>Save as .md</button>
          </div>
        {:else if guest.write}
          <Items bind:this={items} body={guest.body} save={(before, now) => guest!.save(before, now)} start="none" />
          <p class="state" role="status">{guest.problem ? `Not saved yet. ${guest.problem}` : guest.waiting ? "Saving…" : "Everyone with this link can change it"}</p>
        {:else}
          {#if guest.waiting}<p class="danger" role="alert">{guest.over ? "This link was revoked" : "This link can't change the checklist anymore"}, so your last changes weren't saved. Copy what you need.</p>{/if}
          <div class="list"><Checks {list} /></div>
        {/if}
      {:else if poll}
        {#if poll.gone}<p class="error" role="alert">{gone}</p>{:else}<div class="asked"><Poll {poll} votes={poll.state.write === true} /></div>{/if}
      {:else if error}
        <p class="error" role="alert">{error}</p>
        {#if retry}<button class="primary" onclick={open}>Try again</button>{/if}
      {:else}
        <p class="late">Loading…</p>
      {/if}
    </div>
    {#if report}<a class="under" href="mailto:{report}?subject=Report%20a%20public%20link&body={encodeURIComponent(`${location.href}\n\nWhat is illegal about it, and why:\n\nMy name (not needed if it's about sexual abuse of children):\n\nWhat I say here is true and complete as far as I know.\n`)}">Report this {what}</a>{/if}
  </section>
  {#if cloud}
    <section class="pitch">
      <h2>Now send something to yourself</h2>
      <div class="about">
        <div>
          <p>Whoever sent you this link uses Noteheim, a chat with yourself that nobody else can read. Send a photo, a link or a PDF from your laptop and open it on your phone.</p>
          <p class="small">{#if poll}Polls are free, for you and for everybody who votes.{:else if snippet}Sharing a text like this one is free.{:else if guest}Sharing a checklist to look at is free. Links that can change it are in the <a href="{SITE}/#plans">paid plans</a>.{:else}Links for other people, like this one, are in the <a href="{SITE}/#plans">paid plans</a>.{/if}</p>
        </div>
        <div class="start"><a class="button" href="/">Create free account</a><a href="{SITE}/download">Android, Windows, macOS and Linux apps</a></div>
      </div>
      <img src="/devices.webp" srcset="/devices-1200.webp 1200w, /devices.webp 2400w" sizes="(max-width: 860px) 118vw, min(100vw, 1160px)" loading="lazy" width="2400" height="1200" alt="The same chat with a file, a voice memo and a checklist is open on a laptop and on an Android phone" />
    </section>
    {#if sealed}
      <section class="ours">
        <div>
          <h2>You can open this {what}. We can't.</h2>
          <p>The key is in your link, after the #. Browsers never send that part to a server, so we don't have it.</p>
        </div>
        <div>
          <h3>The {f ? "name of the file" : what} on our server</h3>
          <p class="sealed">{sealed.slice(0, 180)}</p>
        </div>
      </section>
    {/if}
    <footer><a href={SITE}>noteheim.com</a><a href="{SITE}/terms">Terms</a><a href="{SITE}/privacy">Privacy</a><a href="https://github.com/noteheim/noteheim">Source code</a></footer>
  {:else}
    <a class="friendly" href={SITE}>
      <img class="icon" src="/icon.svg" alt="" width="56" height="56" />
      <span><b>Shared with Noteheim</b>A free chat with yourself, on all your devices. <u>See more</u></span>
      <img class="devices" src="/devices-cut.webp" alt="" width="880" height="493" />
    </a>
  {/if}
</main>

<style>
  main { --side: max(20px, calc((100% - 1160px) / 2)); flex: 1; min-height: 0; display: flex; flex-direction: column; overflow: auto; background: var(--canvas); }
  main > * { flex: none; }
  h1, h2, h3, p { margin: 0; }

  .stage { position: relative; z-index: 0; flex: 1 0 auto; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 16px; padding: 40px 20px 28px; }
  .stage::before { content: ""; position: absolute; inset: 0; z-index: -1; background: var(--staff); mask: url("/staff.svg") center/cover no-repeat; }
  /* The file looks like a note in the app. */
  .note { width: min(100%, 460px); overflow: hidden; border-radius: 22px 22px 6px 22px; background: var(--note); overflow-wrap: anywhere; }
  .note p { color: var(--quiet-on-note); }
  .note > p { padding: 16px 20px; }
  .note > .error { font-size: 18px; color: var(--ink); }
  .note > .error + .primary { margin: 0 20px 20px; }
  .note p.danger { padding-top: 0; color: var(--danger); }
  /* The picture decides the width, but there is always space for the button. */
  .media { width: fit-content; min-width: min(100%, 340px); max-width: 100%; }
  .preview { display: grid; place-items: center; background: center/cover no-repeat; }
  .preview :is(img, video) { animation: appear 0.2s; display: block; max-width: 100%; max-height: 54dvh; }
  .sized { width: min(100vw - 40px, 1000px, 54dvh * var(--ratio), var(--width)); max-width: 100%; }
  /* The blur stays only next to a narrow picture and not behind a transparent one. */
  .sized :is(img, video) { width: 100%; height: 100%; max-height: none; object-fit: contain; background: var(--note); }
  .file { display: flex; flex-wrap: wrap; align-items: center; gap: 12px 14px; padding: 14px 16px; }
  .place { width: min(460px, 100vw - 40px); }
  .place :global(.map) { height: min(46dvh, 380px); }
  .place :global(.about) { padding: 12px 16px; }
  .sheet { --quiet: var(--quiet-on-note); --line: color-mix(in srgb, var(--ink) 10%, transparent); padding: 10px 0 4px; }
  .sheet p.danger { padding-top: 6px; }
  .sheet .state { padding: 6px 14px 10px; font-size: 13px; }
  .text { --code: var(--note-code); width: min(100%, 760px); padding: 0; }
  article { padding: 30px clamp(20px, 6%, 44px) 26px; font-size: 17px; user-select: text; }
  article h1 { margin-bottom: 14px; font-size: 30px; line-height: 1.2; text-wrap: balance; }
  .note .plain { white-space: pre-wrap; color: inherit; }
  .text .file { padding: 12px clamp(20px, 6%, 44px); border-top: 1px solid var(--line); }
  .text .secondary { min-height: 44px; background: color-mix(in srgb, var(--ink) 7%, transparent); }
  .list { padding: 4px 16px 10px; user-select: text; }
  .asked { padding: 16px 18px; }
  .asked :global(.question) { font-size: 19px; }
  .badge { flex: none; width: 54px; height: 54px; display: grid; place-items: center; border-radius: 12px; background: var(--marigold); color: var(--on-marigold); font-size: 15px; font-weight: 650; }
  .media .file { width: 0; min-width: 100%; }
  .meta { flex: 1 1 150px; min-width: 0; }
  h1 { font-size: 18px; line-height: 1.3; font-weight: 650; }
  .meta p { font-size: 14px; }
  .file .primary { display: flex; align-items: center; justify-content: center; gap: 8px; font-variant-numeric: tabular-nums; }
  .sound { flex: 1 1 220px; min-width: 0; }
  .under { font-size: 14px; color: var(--quiet); }
  .friendly { display: flex; align-items: center; justify-content: center; gap: 16px; padding: 0 20px max(24px, env(safe-area-inset-bottom)); background: var(--bar); color: var(--quiet); font-size: 16px; line-height: 1.5; text-decoration: none; }
  .friendly .icon { flex: none; margin-top: 24px; }
  .friendly span { max-width: 240px; padding-top: 24px; text-wrap: balance; }
  .friendly b { display: block; margin-bottom: 4px; font-size: 21px; line-height: 1.3; font-weight: 650; color: var(--ink); }
  .friendly u { color: var(--link); white-space: nowrap; }
  main:not(.cloud) .stage { padding-bottom: 60px; }
  /* It looks out of the strip. */
  .friendly .devices { position: relative; width: min(100%, 360px); height: auto; margin: -28px 0 0 40px; }

  /* Like noteheim.com. */
  .cloud .stage { min-height: 58dvh; }
  header, .pitch, .ours, footer { font: 18px/1.5 "Familjen Grotesk", system-ui, -apple-system, "Segoe UI", Roboto, "Noto Sans", sans-serif; }
  header, .pitch { background: var(--marigold); color: var(--on-marigold); --link: var(--on-marigold); }
  header { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 14px var(--side); font-weight: 600; }
  header a { text-decoration: none; }
  header a:hover { text-decoration: underline; }
  .logo { display: flex; align-items: center; gap: 10px; font-weight: 700; font-size: 22px; letter-spacing: -0.02em; }
  h2 { font-size: clamp(40px, 6.4vw, 84px); line-height: 0.98; font-weight: 700; letter-spacing: -0.04em; text-wrap: balance; }
  .pitch { padding: 64px var(--side) 0; overflow: hidden; }
  .about { display: grid; grid-template-columns: 1fr auto; align-items: end; gap: 28px 64px; margin-top: 28px; }
  .about p { max-width: 54ch; font-size: 21px; line-height: 1.4; text-wrap: pretty; }
  .about .small { margin-top: 12px; font-size: 16px; }
  .start { display: grid; gap: 12px; justify-items: center; font-size: 16px; }
  .button { width: 100%; min-height: 56px; display: grid; place-items: center; padding: 0 28px; border-radius: 12px; background: var(--on-marigold); color: #fff; font-size: 19px; font-weight: 600; text-decoration: none; }
  .button:hover { background: #000; }
  .pitch img { display: block; width: 100%; height: auto; margin-top: 32px; mask-image: linear-gradient(90deg, transparent, #000 6% 94%, transparent); }
  .ours { display: grid; grid-template-columns: 1fr 1fr; gap: 40px 64px; align-items: center; padding: 88px var(--side); background: #1c2326; color: #98a5aa; }
  .ours h2 { font-size: clamp(36px, 4.6vw, 60px); line-height: 1.05; color: #e8edee; }
  .ours h2 + p { max-width: 48ch; margin-top: 20px; }
  h3 { margin-bottom: 12px; font-size: 16px; font-weight: 600; color: #e8edee; }
  .sealed { font: 500 clamp(17px, 1.8vw, 24px)/1.45 ui-monospace, "SF Mono", Menlo, Consolas, monospace; color: var(--marigold); overflow-wrap: anywhere; }
  footer { display: flex; flex-wrap: wrap; gap: 8px 28px; padding: 28px var(--side); font-size: 16px; background: var(--bar); }
  @media (max-width: 860px) {
    .pitch { padding-top: 44px; }
    .about, .ours { grid-template-columns: 1fr; }
    .start { justify-items: stretch; text-align: center; }
    .pitch img { width: 118vw; max-width: none; margin-inline: -9vw; }
    .ours { padding-block: 64px; }
  }
  @media (max-width: 760px) {
    .friendly { flex-wrap: wrap; row-gap: 0; }
    /* The margins fill the row, so the text is always under it. */
    .friendly .devices { order: -1; margin-inline: calc((100% - min(100%, 360px)) / 2); }
    .friendly span { max-width: min(240px, 100% - 72px); }
  }
  @media (max-width: 480px) {
    header { font-size: 16px; white-space: nowrap; }
    .file .primary { flex: 1 0 100%; }
  }
</style>
