<script lang="ts">
  import { renderSVG } from "uqr";
  import { untrack } from "svelte";
  import { addPerson, changePassword as change, createPairCode, deleteAccount } from "../lib/account";
  import { api, ApiError, isDesktop, server, setServer, SITE } from "../lib/api";
  import { getAccount, getPlans, manage, nextPlan, setFull, type Account, type Plans } from "../lib/cloud";
  import { parsePlace } from "../lib/geo";
  import { formatSize, formatSpace } from "../lib/media";
  import { checkNow, gtk, installUpdate, isTouch, openLink, setUpdates, updates } from "../lib/platform";
  import { canPush, setPush } from "../lib/reminders";
  import { listLinks, revokeLink, type Link } from "../lib/linked";
  import { parseList } from "../lib/list";
  import { parsePoll } from "../lib/poll";
  import { parseSnippet } from "../lib/snippet";
  import { speech } from "../lib/speech.svelte";
  import { addLanguage, languages, removeLanguage, sizeOf } from "../lib/transcribe";
  import { store } from "../lib/store.svelte";
  import { stop } from "../lib/sync";
  import { ago } from "../lib/text";
  import { fade, grow, leave, slide, smooth, ui } from "../lib/ui.svelte";
  import { version } from "../../package.json";
  import Icon from "./Icon.svelte";

  let { signedOut }: { signedOut: () => void } = $props();

  interface Session { id: number; device: string; last_seen: number; current: boolean }
  interface User { id: number; name: string; is_admin: boolean }
  const titles = { "": "Settings", devices: "Devices", links: "Public links", speech: "Transcripts", people: "People", person: "Add person", password: "Change password", plan: "Plan", leave: "Delete account", about: "About" };
  const SOURCE = "https://github.com/noteheim/noteheim";
  type Page = keyof typeof titles;

  let dialog: HTMLDialogElement;
  let content: HTMLElement;
  let page = $state<Page>(ui.settings === "speech" ? "speech" : "");
  let sessions = $state.raw<Session[] | null>(null);
  let users = $state.raw<User[] | null>(null);
  let links = $state.raw<(Link & { name: string })[] | null>(null);
  let account = $state.raw<Account | null>(null);
  let plans = $state.raw<Plans | null>(null);
  const plan = $derived(plans?.plans.find((p) => p.id === account?.plan));
  const more = $derived(plans && account && nextPlan(plans, account.plan));
  let qr = $state("");
  let busy = $state(false);
  let failed = $state("");
  let old = $state("");
  let fresh = $state("");
  let name = $state("");
  const chosen = $derived(languages.filter((l) => speech.langs.includes(l.code)));
  const rest = $derived(languages.filter((l) => !chosen.includes(l)));
  /** The browser's first language that isn't there yet, or English. */
  let language = $derived(([...navigator.languages, "en"].map((n) => rest.find((l) => l.code.split(/[-_]/)[0] === n.split("-")[0].replace("nb", "no"))).find(Boolean) ?? rest[0]).code);
  let shown = $state(false);

  const origin = server.url || location.origin;
  const at = new URL(origin);
  const local = /^(localhost|127\..*|\[::1\]|0\.0\.0\.0)$/.test(at.hostname);

  async function attempt(f: () => Promise<unknown>) {
    const from = page;
    failed = "";
    try {
      await f();
    } catch (e) {
      if (page === from) failed = e instanceof ApiError ? e.message : "The server can't be reached.";
    }
  }
  async function run(f: () => Promise<unknown>) {
    if (busy) return;
    busy = true;
    await attempt(f);
    busy = false;
  }
  async function load() {
    if (page === "devices") sessions = (await api<Session[]>("GET", "/api/sessions")).sort((a, b) => +b.current - +a.current);
    if (page === "people") users = await api("GET", "/api/users");
    if (page === "plan") {
      void getPlans().then((p) => (plans = p), () => {}); // only for the names and prices
      account = await getAccount();
    }
    if (page === "links") {
      const [all, notes] = await Promise.all([listLinks(), store.all()]);
      const names = new Map(notes.flatMap((m) => m.files.map((f) => [f.id, f.name])));
      const bodies = new Map(notes.map((m) => [m.id, m.body]));
      const named = (s: Link) => {
        if (!["file", "place", "note", "poll"].includes(s.kind)) return "something from a newer version";
        const body = bodies.get(s.message_id);
        if (s.file_id) return names.get(s.file_id);
        if (body === undefined) return undefined;
        if (s.kind === "place") return parsePlace(body)?.live ? "a live location" : "a location";
        if (s.kind === "poll") return parsePoll(body)?.question ?? "a poll";
        const snippet = parseSnippet(body);
        if (snippet) return snippet.title || "a snippet";
        const list = parseList(body);
        return list?.title || list?.rows[0]?.text || "a checklist";
      };
      links = all.map((s) => ({ ...s, name: named(s) ?? "something that isn't on this device yet" }));
    }
  }
  const parent = (p: Page): Page => (p === "person" ? "people" : p === "leave" ? "plan" : "");
  function go(to: Page) {
    dialog.focus(); // the button that was pressed is about to disappear
    slide(content, to === parent(page) ? -24 : 24);
    content.scrollTop = 0;
    page = to;
    qr = old = fresh = name = "";
    shown = false;
    void attempt(load);
  }

  const pair = () =>
    run(async () => {
      // Generated here from our own address and hex codes, so it is safe to insert as markup.
      qr = renderSVG(`${origin}/pair#${await createPairCode()}`, { border: 2 });
    });
  // The code disappears when it expires, or as soon as the other device has used it.
  $effect(() => {
    if (!qr) return;
    const before = untrack(() => sessions)?.map((s) => s.id);
    const expiry = setTimeout(() => (qr = ""), 300_000);
    const check = setInterval(async () => {
      await load().catch(() => {});
      const added = before && qr && sessions?.find((s) => !before.includes(s.id));
      if (!added) return;
      qr = "";
      ui.say(`${added.device || "The other device"} is signed in`);
    }, 2000);
    return () => (clearTimeout(expiry), clearInterval(check));
  });

  const submit = (f: () => Promise<unknown>) => (e: SubmitEvent) => (e.preventDefault(), run(f));
  const changePassword = submit(async () => {
    await change(old, fresh);
    go("");
    ui.say("Password changed. Other devices were signed out.");
  });
  const addUser = submit(async () => {
    const added = name.trim();
    await addPerson(added, fresh);
    go("people");
    ui.say(`Added ${added}`);
  });

  async function signOutDevice(s: Session) {
    if (!(await ui.ask(`Sign out ${s.device || "this unknown device"}?`, "Sign out"))) return;
    await run(async () => (await api("DELETE", `/api/sessions/${s.id}`), await load()));
  }
  async function revoke(s: Link & { name: string }) {
    if (!(await ui.ask(`Revoke the link to ${s.name.replace(/\?$/, "")}? It stops working for everyone who has it.`, "Revoke"))) return;
    await run(async () => (await revokeLink(s.file_id ?? s.message_id, s.write ? "write" : "read"), await load()));
  }
  async function removeUser(u: User) {
    if (!(await ui.ask(`Remove ${u.name} and delete all their notes and files?`, "Remove"))) return;
    await run(async () => (await api("DELETE", `/api/users/${u.id}`), await load()));
  }

  // Bought or changed in another window, and the server says so here.
  $effect(() => {
    if (store.me?.plan && page === "plan") untrack(() => void attempt(load));
  });
  const choose = (full: Account["full"]) => run(async () => (await setFull(full), (account = { ...account!, full })));
  const erase = submit(async () => {
    await deleteAccount(old);
    localStorage.removeItem("draft");
    ui.settings = false;
    await stop();
    signedOut();
    ui.say("Your account and everything in it was deleted");
  });
  const day = (t: number) => new Date(t).toLocaleDateString([], { dateStyle: "long" });

  async function signOut() {
    if (store.outbox.length && !(await ui.ask("Some messages haven't been saved to the server yet and will be lost. Sign out anyway?", "Sign out"))) return;
    busy = true;
    await api("POST", "/api/logout").catch(() => {});
    setServer({ ...server, token: "", media_key: "" });
    localStorage.removeItem("draft");
    ui.settings = false;
    await stop();
    signedOut();
  }

  function setUpSync() {
    ui.settings = false;
    signedOut();
  }
  async function deleteAll() {
    if (!(await ui.ask("Delete all notes and files on this device? There is no other copy of them.", "Delete all"))) return;
    busy = true;
    localStorage.removeItem("draft");
    ui.settings = false;
    await stop();
    signedOut();
  }

  /** Undefined until the app has answered, null when it never checks. */
  let daily = $state<boolean | null>();
  if (isDesktop) void updates().then((on) => (daily = on));
  const mine = `You have version ${version}`;
  let checking = $state(false);
  /** What the last check by hand came to. */
  let answer = $state(mine);
  async function check() {
    checking = true;
    try {
      const found = await checkNow();
      answer = found ? `Noteheim ${found.version} is here. Flatpak installs it with your other updates` : `You have the newest version, ${version}`;
    } catch {
      answer = "The check didn't work. Are you online?";
    }
    checking = false;
  }
  async function switchUpdates() {
    const on = !daily;
    try {
      await setUpdates(on);
      daily = on;
      answer = mine;
    } catch {
      ui.say("The setting couldn't be saved.");
    }
  }

  function open(d: HTMLDialogElement) {
    dialog = d;
    d.showModal();
    d.focus(); // and not the close button, which would open with a ring around it
  }
  const focus = (el: HTMLElement) => el.focus();
  const reveal = (el: HTMLElement) => el.scrollIntoView({ block: "nearest" });

</script>

{#snippet row(to: Page, detail: string)}
  <button class="row" onclick={() => go(to)}><span>{titles[to]}<small>{detail}</small></span><Icon name="next" size={20} /></button>
{/snippet}

{#snippet updateRow()}
  {#if isDesktop}
    {#if daily !== null}
      <!-- One button for all of it, so that it keeps the focus. -->
      <div class="row">
        <span role="status">Updates<small>{checking ? "Checking…" : ui.update ? `Noteheim ${ui.update} is here, you have ${version}` : answer}</small></span>
        <button class={ui.update ? "primary" : "secondary"} onclick={ui.update ? installUpdate : check} disabled={checking || ui.updating}>{ui.updating ? "Updating…" : ui.update ? "Update" : "Check now"}</button>
      </div>
    {/if}
    <button class="row" role="switch" aria-checked={daily ?? false} onclick={switchUpdates} disabled={daily == null}>
      <span>Check for updates automatically<small>{daily === null ? "Turned off on this computer" : "Once a day. Update checks send anonymous stats"}</small></span>
      <span class="switch"></span>
    </button>
  {/if}
{/snippet}

{#snippet mapsRow()}
  <button class="row" role="switch" aria-checked={ui.maps} onclick={() => ((ui.maps = !ui.maps), localStorage.setItem("maps", ui.maps ? "always" : "tap"))}>
    <span>Show maps right away<small>{ui.maps ? "OpenFreeMap sees your IP address and the area of the map" : "Only after you tap one"}</small></span>
    <span class="switch"></span>
  </button>
{/snippet}

<!-- On Linux it's in the menu of the window, see desktop/src/linux/window.rs. -->
{#snippet aboutRow()}
  {#if !gtk}{@render row("about", `Version ${version}, license and source code`)}{/if}
{/snippet}

{#snippet website(title: string, detail: string, url: string)}
  <a class="row" href={url} target="_blank" rel="noopener noreferrer" onclick={(e) => openLink(e, url)}><span>{title}<small>{detail}</small></span><Icon name="next" size={20} /></a>
{/snippet}

{#snippet speechRow()}
  {@render row("speech", speech.langs.length ? `On for ${chosen.map((l) => l.name).join(", ")}` : "Off. Turns memos into text on this device")}
{/snippet}

{#snippet problem()}
  {#if failed}<p class="danger" role="alert" transition:grow {@attach reveal}>{failed}</p>{/if}
{/snippet}

{#snippet waiting()}
  {#if failed}<button class="secondary" onclick={() => attempt(load)}>Try again</button>{:else}<p class="late">Loading…</p>{/if}
{/snippet}

{#snippet newPassword(label: string)}
  <label>{label}, at least 8 characters <input class="field" type={shown ? "text" : "password"} bind:value={fresh} autocomplete="new-password" autocapitalize="off" spellcheck="false" minlength="8" required /></label>
  <label class="check"><input type="checkbox" bind:checked={shown} />Show password</label>
{/snippet}

<dialog aria-labelledby="settings-title" tabindex="-1" {@attach open} {@attach smooth} out:leave|global onclose={() => (ui.settings = false)} onpointerdown={(e) => e.target === dialog && dialog.close()}>
  <header>
    {#if page}<button class="icon-button" aria-label="Back" onclick={() => go(parent(page))}><Icon name="back" /></button>{/if}
    <h1 id="settings-title">{titles[page]}</h1>
    <button class="icon-button" aria-label="Close" onclick={() => dialog.close()}><Icon name="close" /></button>
  </header>
  <div class="page" bind:this={content}>
    {#if page === "devices"}
      <section>
        <h2>{isTouch ? "Add another device" : "Add your phone"}</h2>
        {#if local}
          <p>You are using Noteheim at <span class="address">{at.host}</span>, which only works on this computer. Open it at an address your phone can reach, and the code to scan will be here. For example:</p>
          <dl>
            <dt>On your Wi-Fi, with this computer's IP address</dt>
            <dd>http://192.168.1.20{at.port && `:${at.port}`}</dd>
            <dt>From anywhere, with your own domain</dt>
            <dd>https://notes.example.com</dd>
          </dl>
        {:else if qr}
          <div class="qr" in:fade role="img" aria-label="Code to scan with another device">{@html qr}</div>
          <p>Scan it with the {isTouch ? "other device's" : "phone's"} camera. The code works once, for 5 minutes.</p>
        {:else}
          <p>Sign in on another device by scanning a code instead of typing the address and password.</p>
          <button class="primary" onclick={pair} disabled={busy}>Show code</button>
        {/if}
        {@render problem()}
      </section>
      <section>
        <h2>Signed in</h2>
        {#if sessions}
          <ul in:fade>
            {#each sessions as s (s.id)}
              <li out:grow><span>{s.device || "Unknown device"}<small>{s.current ? "This device" : `Last used ${ago(s.last_seen)}`}</small></span>
                {#if !s.current}<button class="secondary" aria-label="Sign out {s.device || 'unknown device'}" onclick={() => signOutDevice(s)} disabled={busy}>Sign out</button>{/if}</li>
            {/each}
          </ul>
        {:else}
          {@render waiting()}
        {/if}
      </section>
    {:else if page === "links"}
      <section>
        <p>Anyone with one of these links can open its file, location, checklist, snippet or poll without signing in. To make one, choose "Public link" in the menu of a note.</p>
        {@render problem()}
        {#if links}
          <ul in:fade>
            {#each links as s (s.token)}
              <li out:grow><span class="shared">{s.name}<small>{s.write ? (s.kind === "poll" ? "Can vote. " : "Can change it. ") : s.kind === "poll" || s.kind === "note" ? "Read-only. " : ""}Created {ago(s.created_at)}</small></span>
                <button class="secondary" aria-label="Revoke the link to {s.name}" onclick={() => revoke(s)} disabled={busy}>Revoke</button></li>
            {:else}
              <li in:fade>There are no public links.</li>
            {/each}
          </ul>
        {:else}
          {@render waiting()}
        {/if}
      </section>
    {:else if page === "speech"}
      <section>
        <p>Turns your voice memos into text on this device, right after you record them. The recordings aren't sent anywhere.</p>
        {#if chosen.length}
          <ul in:fade>
            {#each chosen as l (l.code)}
              <li out:grow><span>{l.name}</span><button class="secondary" aria-label="Remove {l.name}" onclick={() => run(() => removeLanguage(l.code))} disabled={busy || speech.part !== null}>Remove</button></li>
            {/each}
          </ul>
        {/if}
      </section>
      <section>
        {#if speech.part !== null}
          <h2 id="download">Downloading… {Math.floor(speech.part * 100)}%</h2>
          <progress value={speech.part} aria-labelledby="download"></progress>
        {:else}
          <label>{chosen.length ? "Another language that you speak" : "Language that you speak"}
            <select class="field" bind:value={language}>
              {#each rest as l (l.code)}<option value={l.code}>{l.name}</option>{/each}
            </select>
          </label>
          <button class="primary" onclick={() => run(() => addLanguage(language))} disabled={busy}>{sizeOf(language) ? `Download, ${formatSize(sizeOf(language))}` : "Add"}</button>
          <p>{sizeOf(language) ? "It comes from GitHub, which sees your IP address." : "It's already on this device."}{chosen.length ? "" : " After that it works without the internet."}</p>
        {/if}
        {@render problem()}
      </section>
    {:else if page === "people"}
      <section>
        <p>Everyone has their own private notes.</p>
        {@render problem()}
        {#if users}
          <ul in:fade>
            {#each users as u (u.id)}
              <li out:grow><span>{u.name}{#if u.is_admin}<small>Admin</small>{/if}</span>
                {#if u.id !== store.me?.id}<button class="secondary" aria-label="Remove {u.name}" onclick={() => removeUser(u)} disabled={busy}>Remove</button>{/if}</li>
            {/each}
          </ul>
          <button class="primary" onclick={() => go("person")}>Add person</button>
        {:else}
          {@render waiting()}
        {/if}
      </section>
    {:else if page === "person"}
      <form aria-busy={busy} onsubmit={addUser}>
        <p>They sign in at <span class="address">{at.host}</span> with this name and password.</p>
        <label>Name <input class="field" bind:value={name} autocomplete="off" autocapitalize="off" spellcheck="false" maxlength="64" required {@attach focus} /></label>
        {@render newPassword("Password")}
        <button class="primary" disabled={busy}>Add person</button>
        {@render problem()}
      </form>
    {:else if page === "password"}
      <form aria-busy={busy} onsubmit={changePassword}>
        <input type="text" value={store.me?.name} autocomplete="username" hidden />
        <label>Current password <input class="field" type="password" bind:value={old} autocomplete="current-password" required {@attach focus} /></label>
        {@render newPassword("New password")}
        <p>Your other devices will be signed out.</p>
        <button class="primary" disabled={busy}>Change password</button>
        {@render problem()}
      </form>
    {:else if page === "plan"}
      {#if account}
        <section>
          <h2>{plan?.name ?? account.plan}{#if plan && account.plan !== "free"}, {(account.yearly && plan.year?.price) || plan.price}{/if}</h2>
          <meter min="0" max={account.space} high={account.space * 0.9} value={account.used} aria-label="Space used"></meter>
          <p>
            {#if account.used > account.space * 0.9 && more}You've used {formatSpace(account.used)} of {formatSpace(account.space)}. {more.name} gives you {more.space} for {more.price}.
            {:else}{formatSize(account.used)} of {formatSpace(account.space)} used{/if}
          </p>
          {#if account.grace}<p class="danger">{account.plan === "free" ? "Your plan has ended." : "Your files don't fit into your new plan."} You can read and download everything until {day(account.grace)}. Then the oldest files are deleted until the rest fits, and your notes stay.</p>
          {:else if account.until}<p>{account.renews ? "Renews" : "Ends"} on {day(account.until)}</p>{/if}
          <div class="buttons">
            {#if account.plan !== "power"}<button class="primary" onclick={() => (ui.plans = "")}>Get more space</button>{:else}<button class="secondary" onclick={() => (ui.plans = "")}>See plans</button>{/if}
            {#if account.paid}<button class="secondary" onclick={() => run(manage)} disabled={busy}>Manage payments</button>{/if}
          </div>
          {@render problem()}
        </section>
        <fieldset>
          <legend>When your space is full</legend>
          <label class="check"><input type="radio" name="full" checked={account.full === "ask"} onchange={() => choose("ask")} disabled={busy} />Ask me</label>
          <label class="check"><input type="radio" name="full" checked={account.full === "always"} onchange={() => choose("always")} disabled={busy} />Delete the oldest files</label>
          <p>{account.full === "always" ? "Your notes stay, with small previews of the files. Deleted files can't be brought back." : "New files wait on your device until you decide."}</p>
        </fieldset>
        <nav><button class="row danger" onclick={() => go("leave")}>Delete account</button></nav>
      {:else}
        <section>{@render problem()}{@render waiting()}</section>
      {/if}
    {:else if page === "leave"}
      <form aria-busy={busy} onsubmit={erase}>
        <p>This deletes all your notes and files from Noteheim and from this device, and signs out your other devices.{#if account?.paid}&nbsp;Your plan is cancelled too and the rest of it isn't paid back.{/if} It can't be undone.</p>
        <input type="text" value={store.me?.name} autocomplete="username" hidden />
        <label>Password <input class="field" type="password" bind:value={old} autocomplete="current-password" required {@attach focus} /></label>
        <button class="secondary danger" disabled={busy}>Delete my account</button>
        {@render problem()}
      </form>
    {:else if page === "about"}
      <section class="about">
        <img src="/icon.svg" alt="" width="72" height="72" />
        <h2>Noteheim</h2>
        <p>A chat with yourself, on every device</p>
        <p class="version">Version {version}</p>
        <p>© PoppyCake s. r. o.</p>
      </section>
      <nav>
        {@render website("Website", new URL(SITE).host, SITE)}
        {@render website("License", "GPL-3.0, free software without any warranty", `${SOURCE}/blob/main/LICENSE`)}
        {@render website("Source code", "github.com/noteheim/noteheim", SOURCE)}
        {@render website("Report a problem", "Opens the issues on GitHub", `${SOURCE}/issues`)}
      </nav>
    {:else if store.local}
      <section>
        <h2>Your notes are only {isDesktop ? "on this device" : "in this browser"}</h2>
        <p>If you {isDesktop ? "lose it" : "clear its data or lose the device"}, they are gone. With an account they are also on your other devices, encrypted so that only you can read them.</p>
        <button class="primary" onclick={setUpSync}>Set up sync</button>
      </section>
      <nav>
        {@render speechRow()}
        {@render mapsRow()}
        {@render updateRow()}
        {@render aboutRow()}
        <button class="row danger" onclick={deleteAll} disabled={busy}>Delete all notes on this device</button>
      </nav>
    {:else}
      <p class="me">Signed in to <span class="address">{at.host}</span> as <span class="address">{store.me?.name}</span></p>
      <nav>
        {#if server.cloud}{@render row("plan", "Your space, and what happens when it's full")}{/if}
        {@render row("devices", isTouch ? "Add another device, or sign one out" : "Add your phone, or sign out a device")}
        {@render row("links", "What you shared, and revoking it")}
        {#if store.me?.is_admin}{@render row("people", "Who can use this server")}{/if}
        {@render row("password", "Signs out your other devices")}
        {#if !isDesktop}
          <button class="row" role="switch" aria-checked={store.push} onclick={() => run(() => setPush(!store.push))} disabled={busy || !canPush}>
            <span>Reminders when Noteheim is closed<small>{canPush ? "Wakes up this device. The server will know the times of your reminders" : "Needs HTTPS, and on an iPhone the app on the Home Screen"}</small></span>
            <span class="switch"></span>
          </button>
        {/if}
        {@render speechRow()}
        {@render mapsRow()}
        {@render updateRow()}
        {@render aboutRow()}
        <button class="row danger" onclick={signOut} disabled={busy}>Sign out</button>
      </nav>
      {@render problem()}
    {/if}
  </div>
</dialog>

<style>
  dialog { --top: min(12dvh, 100px); width: min(100%, 460px); max-width: none; max-height: calc(100dvh - 2 * var(--top)); margin: var(--top) auto auto; padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); overflow: hidden; outline: none; }
  dialog { display: flex; flex-direction: column; }
  header { flex: none; display: flex; align-items: center; padding: 8px; }
  /* Scrolls instead of the dialog, so its scrollbar isn't mistaken for a click next to the dialog. */
  .page { flex: auto; min-height: 0; overflow: hidden auto; overscroll-behavior: contain; padding: 0 20px 8px; }
  h1 { flex: 1; margin: 0 0 0 12px; font-size: 20px; font-weight: 650; }
  header .icon-button + h1 { margin-left: 4px; }
  h2 { margin: 0; font-size: 16px; font-weight: 600; }
  section { display: grid; gap: 10px; justify-items: start; padding: 8px 0 16px; }
  section + section { border-top: 1px solid var(--line); padding-top: 16px; }
  .about { justify-items: center; gap: 4px; text-align: center; }
  .about img { margin-bottom: 8px; }
  .page .about h2 { font-size: 20px; }
  .version { user-select: text; -webkit-user-select: text; }
  /* The rows reach the edges of the dialog, so that all of it can be pressed. */
  nav { margin: 8px -20px 0; }
  .row { width: 100%; min-height: 60px; padding: 8px 20px; display: flex; align-items: center; justify-content: space-between; gap: 12px; text-align: left; border-top: 1px solid var(--line); }
  a.row { color: inherit; text-decoration: none; }
  div.row { background: none !important; } /* Only the button in it can be pressed. */
  .row > button { flex: none; }
  .row :global(svg) { flex: none; color: var(--quiet); }
  .row:active:not(:disabled) { background: var(--field); }
  .row:focus-visible { outline-offset: -2px; }
  select { font: inherit; color: inherit; }
  /* The browsers' own ones are glossy and green. */
  meter, progress { appearance: none; display: block; width: 100%; height: 8px; border: 0; border-radius: 4px; background: var(--field); overflow: hidden; }
  ::-webkit-meter-inner-element { display: block; height: 100%; }
  ::-webkit-meter-bar, ::-webkit-progress-bar { position: static; height: 100%; border: 0; border-radius: 0; background: none; }
  ::-webkit-meter-optimum-value, ::-webkit-progress-value { border-radius: 4px; background: var(--marigold); }
  ::-webkit-meter-suboptimum-value { border-radius: 4px; background: var(--danger); }
  ::-moz-meter-bar, ::-moz-progress-bar { border-radius: 4px; background: var(--marigold); }
  :-moz-meter-sub-optimum::-moz-meter-bar { background: var(--danger); }
  p { margin: 0; font-size: 15px; color: var(--quiet); overflow-wrap: anywhere; }
  p.danger { scroll-margin-bottom: 16px; color: var(--danger); }
  ul { width: 100%; margin: 0; padding: 0; list-style: none; display: grid; gap: 10px; }
  li { display: flex; align-items: center; justify-content: space-between; gap: 12px; min-height: 40px; }
  li span { min-width: 0; overflow-wrap: anywhere; }
  li button { flex: none; }
  .shared::first-letter { text-transform: uppercase; }
  small { display: block; font-size: 13px; color: var(--quiet); }
  form { padding: 8px 0 16px; display: grid; gap: 12px; justify-items: start; }
  label { width: 100%; display: grid; gap: 4px; font-size: 14px; }
  .check { width: auto; display: flex; align-items: center; gap: 8px; min-height: 32px; cursor: pointer; }
  .check input { width: 18px; height: 18px; margin: 0; accent-color: var(--marigold); }
  form button { min-height: 44px; }
  fieldset { display: grid; gap: 6px; justify-items: start; min-width: 0; margin: 0; padding: 16px 0; border: 0; border-top: 1px solid var(--line); }
  legend { float: left; width: 100%; padding: 0; font-weight: 600; }
  .buttons { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 4px; }
  .buttons button { min-height: 44px; }
  .qr { width: 220px; border-radius: 10px; overflow: hidden; background: #fff; }
  .qr :global(svg) { display: block; }
  .address { color: var(--ink); }
  dl { width: 100%; margin: 0; padding: 12px 14px; box-sizing: border-box; border-radius: 10px; background: var(--field); }
  dt { font-size: 13px; color: var(--quiet); }
  dd { margin: 2px 0 0; font-size: 15px; overflow-wrap: anywhere; }
  dd + dt { margin-top: 10px; }
  @media (hover: hover) {
    .row:hover { background: var(--field); }
  }
  @media (max-width: 520px) {
    dialog { width: 100%; height: 100%; max-height: none; margin: 0; border-radius: 0; animation-name: rise; }
    header { padding-top: calc(8px + env(safe-area-inset-top)); }
    .page { padding-bottom: calc(8px + env(safe-area-inset-bottom)); }
  }
  @media (pointer: coarse) {
    .page button { min-height: 44px; }
  }
</style>
