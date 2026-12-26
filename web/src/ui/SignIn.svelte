<script lang="ts">
  import { claim, resetPassword, sendCode, signIn, status, tryCode, type SignedIn } from "../lib/account";
  import { ApiError, CLOUD, isDesktop, server, setServer, SITE, withScheme, type Refusal } from "../lib/api";
  import { openLink, shell } from "../lib/platform";
  import { store } from "../lib/store.svelte";
  import { ago } from "../lib/text";
  import { NOBODY } from "../lib/types";
  import { slide, ui } from "../lib/ui.svelte";
  import Human from "./Human.svelte";
  import WindowControls from "./WindowControls.svelte";

  let { done, back }: { done: (s: SignedIn) => Promise<void>; back: () => void } = $props();

  /** `account` is the name and password. `email`, `code` and `password` create an account in the cloud or reset its password. */
  type Step = "welcome" | "server" | "account" | "email" | "code" | "password" | "devices";

  const pairing = location.pathname === "/pair" ? location.hash.slice(1) : "";
  const android = /Android/.test(navigator.userAgent);

  const known = !!server.cloud || (!isDesktop && location.origin === CLOUD);
  let cloud = $state(known);
  /** Somebody new, or somebody whose notes are only here. Everyone else goes straight to where they were signed in. */
  let step = $state<Step>(known ? (store.me && !store.local ? "account" : "welcome") : !isDesktop ? "account" : server.url && !store.local ? "server" : "welcome");
  let setup = $state(false);
  let goal = $state<"signup" | "reset">("signup");
  let url = $state(server.cloud ? "" : server.url);
  let name = $state("");
  let password = $state("");
  let shown = $state(false);
  let code = $state("");
  let error = $state("");
  let busy = $state(false);
  let locked = $state(false);
  /** Set while the website checks that this isn't a robot. */
  let checking = $state.raw<{ resolve: (token: string) => void; reject: (e: unknown) => void } | null>(null);
  let devices = $state.raw<Refusal["devices"]>([]);
  /** The web app of your own server asks only for the name and password. */
  const branded = $derived(cloud || known || isDesktop || step === "welcome");
  let instead = (_: number) => {};

  const order: Step[] = ["welcome", "server", "account", "email", "code", "password", "devices"];
  let form: HTMLElement;
  function go(to: Step) {
    if (to !== step) slide(form, order.indexOf(to) < order.indexOf(step) ? -24 : 24);
    step = to;
    error = code = "";
    locked = shown = false;
  }

  async function run(f: () => Promise<unknown>) {
    if (busy) return;
    busy = true;
    error = "";
    locked = false;
    try {
      await f();
    } catch (e) {
      const refused = e instanceof ApiError;
      error = refused ? e.message : cloud ? "Noteheim can't be reached. Check your connection." : "The server can't be reached. Check the address and your connection.";
      locked = refused && !!e.extra.locked;
    }
    busy = false;
  }

  /** The server decides what the next step looks like. */
  const check = async () => {
    const s = await status();
    setup = s.needs_setup;
    cloud = !!s.cloud;
  };
  const useCloud = (next: () => void) =>
    run(async () => {
      cloud = true;
      if (isDesktop) {
        setServer({ url: CLOUD, token: "", media_key: "" });
        await check();
      }
      next();
    });
  async function useAlone() {
    // Safari, and every browser on an iPhone.
    const forgets = /Safari/.test(navigator.userAgent) && !/Chrome|Android/.test(navigator.userAgent) && !matchMedia("(display-mode: standalone)").matches;
    const text = `Your notes will be only in this browser. If you clear its data, they are gone.${forgets ? " It also clears them by itself when you don't open Noteheim for a week. To prevent that, add Noteheim to the Home Screen or the Dock first and start there." : ""}`;
    if (isDesktop || (await ui.ask(text, "Continue", false))) await run(() => done({ me: NOBODY, key: "" }));
  }

  /** With too many devices, the person chooses one to sign out and it is tried again. */
  async function enter(f: (replace?: number) => Promise<SignedIn>) {
    try {
      const s = await f();
      if (pairing) history.replaceState(null, "", "/");
      await done(s);
    } catch (e) {
      if (!(e instanceof ApiError && e.extra.devices)) throw e;
      devices = e.extra.devices;
      instead = (id) => void run(() => enter(() => f(id)));
      step = "devices";
    }
  }
  const pair = () => run(() => enter((replace) => claim(pairing, replace)));

  const human = () => new Promise<string>((resolve, reject) => (checking = { resolve, reject })).finally(() => (checking = null));
  const send = async () => sendCode(goal, name, await human());
  /** After too many wrong passwords, also those of somebody else, the cloud asks for the check. */
  const login = (first = false, empty = false) =>
    enter((replace) =>
      signIn(name, password, first, { replace, empty }).catch(async (e) => {
        if (!(e instanceof ApiError && e.extra.human)) throw e;
        return signIn(name, password, first, { replace, empty, human: await human() });
      }),
    );

  const steps: Partial<Record<Step, () => Promise<unknown>>> = {
    server: async () => {
      // A server answers only its own web app and the desktop app.
      if (!isDesktop) return void (location.href = withScheme(url));
      setServer({ url: withScheme(url), token: "", media_key: "" });
      url = server.url;
      await check();
      go("account");
    },
    account: () => login(setup),
    email: async () => (await send(), go("code")),
    code: async () => {
      await tryCode(goal, name, code);
      password = "";
      step = "password";
    },
    password: async () => {
      if (goal === "signup") return enter(() => signIn(name, password, true, { code }));
      await resetPassword(name, code, password);
      go("account");
      await login();
    },
  };
  const submit = (e: SubmitEvent) => (e.preventDefault(), void run(steps[step]!));

  async function startEmpty() {
    if (await ui.ask("Delete the notes and files in your account? Without a device that can open them they can't be read anymore.", "Delete all")) void run(() => login(false, true));
  }

  const forgot = () => ((goal = "reset"), go("email"));
  const focus = (el: HTMLElement) => el.focus();

  if (!isDesktop && !pairing) {
    void run(async () => {
      await check();
      if (cloud && !known) step = "welcome";
    });
  }
</script>

{#snippet email(label = "E-mail")}
  <label>{label} <input class="field" type="email" bind:value={name} autocomplete="username" autocapitalize="off" spellcheck="false" maxlength="254" required {@attach focus} /></label>
{/snippet}
{#snippet link(href: string, text: string)}<a {href} target="_blank" rel="noopener noreferrer" onclick={(e) => openLink(e, href)}>{text}</a>{/snippet}

{#if shell}
  <header class="titlebar" data-tauri-drag-region="deep">
    <div class="column"><WindowControls side="left" /><WindowControls side="right" /></div>
  </header>
{/if}
<main class={{ branded }}>
  {#if branded}<div class="brand" aria-hidden="true"><img src="/icon.svg" alt="" />Noteheim</div>{/if}
  <form bind:this={form} aria-busy={busy} onsubmit={submit}>
    <img src="/icon.svg" alt="" width="72" height="72" />
    {#if step === "devices"}
      <h1>Too many devices</h1>
      <p>Your plan has {devices!.length}. Choose one to sign out, and this one takes its place.</p>
      <ul>
        {#each devices! as d (d.id)}
          <li><span>{d.device || "Unknown device"}<small>Last used {ago(d.last_seen)}</small></span>
            <button class="secondary" type="button" aria-label="Sign out {d.device || 'unknown device'}" onclick={() => instead(d.id)} disabled={busy}>Sign out</button></li>
        {/each}
      </ul>
      <button class="link" type="button" onclick={() => go(pairing ? "welcome" : "account")} disabled={busy}>Back</button>
    {:else if pairing}
      <h1 class="name">Noteheim</h1>
      <p>Sign in on this device?</p>
      {#if android}
        <a class="primary" href="intent://pair?server={encodeURIComponent(location.origin)}&code={pairing}#Intent;scheme=noteheim;package=com.noteheim.app;end">Open the Android app</a>
        <button class="secondary" type="button" onclick={pair} disabled={busy}>Use it in this browser</button>
      {:else}
        <button class="primary" type="button" onclick={pair} disabled={busy}>Sign in</button>
      {/if}
    {:else if step === "welcome"}
      <h1 class="name big">Noteheim</h1>
      <p class="about">End-to-end encrypted notes on all your devices</p>
      {#if store.local}<p>The notes on this device will be added to your account.</p>{/if}
      <button class="primary" type="button" onclick={() => useCloud(() => ((goal = "signup"), go("email")))} disabled={busy}>Create free account</button>
      <button class="secondary" type="button" onclick={() => useCloud(() => go("account"))} disabled={busy}>Sign in</button>
      <div class="links">
        <button class="link" type="button" onclick={() => ((cloud = false), go("server"))} disabled={busy}>Use my own server</button>
        {#if store.local}
          <button class="link" type="button" onclick={back} disabled={busy}>Back to my notes</button>
        {:else if !store.me}
          <button class="link" type="button" onclick={useAlone} disabled={busy}>Use without an account</button>
        {/if}
      </div>
    {:else if step === "server"}
      <h1 class="name">Noteheim</h1>
      {#if store.local}<p>{isDesktop ? "The notes on this device will be added to your account on the server." : "The notes you have here stay in this browser and don't move to your server."}</p>{/if}
      <label>Server address <input class="field" bind:value={url} placeholder="notes.example.com" autocapitalize="off" spellcheck="false" required /></label>
      <button class="primary" disabled={busy}>Continue</button>
      <button class="link" type="button" onclick={() => go("welcome")} disabled={busy}>Back</button>
    {:else if step === "account"}
      <h1 class={{ name: !setup && !cloud }}>{setup ? "Create your account" : cloud ? "Sign in" : "Noteheim"}</h1>
      {#if setup}<p>This is the first account on this server. You can add more people later in Settings.</p>{/if}
      {#if cloud}
        {@render email()}
      {:else}
        <label>Name <input class="field" bind:value={name} autocomplete="username" autocapitalize="off" spellcheck="false" maxlength="64" required /></label>
      {/if}
      <label>Password <input class="field" type="password" bind:value={password} autocomplete={setup ? "new-password" : "current-password"} minlength={setup ? 8 : undefined} required /></label>
      <button class="primary" disabled={busy}>{setup ? "Create account" : "Sign in"}</button>
      {#if cloud}
        <div class="links">
          <button class="link" type="button" onclick={forgot} disabled={busy}>Forgot password</button>
          <button class="link" type="button" onclick={() => go("welcome")} disabled={busy}>Back</button>
        </div>
      {:else if isDesktop}
        <button class="secondary" type="button" onclick={() => go("server")}>Use another server</button>
      {/if}
    {:else if step === "email"}
      <h1>{goal === "signup" ? "Create free account" : "Forgot password"}</h1>
      {#if goal === "signup"}
        <p>We'll send you a code to check that the address is yours.</p>
      {:else}
        <p>We'll send you a code to set a new one. Your notes can only be opened with a device where you used Noteheim before, because we don't have the key.</p>
      {/if}
      {@render email()}
      <button class="primary" disabled={busy}>Send code</button>
      {#if goal === "signup"}<p class="small">By creating an account you confirm that you're at least 16 and agree to the {@render link(`${SITE}/terms`, "terms")}. The {@render link(`${SITE}/privacy`, "privacy policy")} says what we do with your data.</p>{/if}
      <button class="link" type="button" onclick={() => go(goal === "signup" ? "welcome" : "account")} disabled={busy}>Back</button>
    {:else if step === "code"}
      <h1>Check your e-mail</h1>
      <p>We sent a code with 6 digits to <span class="address">{name.trim()}</span>. It works for 15 minutes.</p>
      <label>Code <input class="field code" bind:value={code} inputmode="numeric" autocomplete="one-time-code" pattern="\s*\d{'{3}'}\s?\d{'{3}'}\s*" title="6 digits" required {@attach focus} /></label>
      <button class="primary" disabled={busy}>Continue</button>
      <div class="links">
        <button class="link" type="button" onclick={() => run(async () => (await send(), (code = ""), ui.say("We sent a new code")))} disabled={busy}>Send a new code</button>
        <button class="link" type="button" onclick={() => go("email")} disabled={busy}>Back</button>
      </div>
    {:else}
      <h1>{goal === "signup" ? "Choose a password" : "Choose a new password"}</h1>
      <p>It locks your notes, and we never see it. If you forget it, only a device that you have used before can open them.</p>
      <input type="text" value={name.trim()} autocomplete="username" hidden />
      <label>Password, at least 8 characters <input class="field" type={shown ? "text" : "password"} bind:value={password} autocomplete="new-password" autocapitalize="off" spellcheck="false" minlength="8" required {@attach focus} /></label>
      <label class="check"><input type="checkbox" bind:checked={shown} />Show password</label>
      <button class="primary" disabled={busy}>{goal === "signup" ? "Create account" : "Set password"}</button>
      <button class="link" type="button" onclick={() => go("email")} disabled={busy}>Back</button>
    {/if}
    {#if checking}<Human {...checking} />{/if}
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    {#if locked}<button class="secondary danger" type="button" onclick={startEmpty} disabled={busy}>Start again without my notes</button>{/if}
  </form>
</main>

<style>
  .titlebar { flex: none; }
  .titlebar .column { display: flex; }
  main { flex: 1; display: grid; place-items: center; overflow: auto; padding: 24px; background: var(--bar); }
  form { width: min(100%, 340px); display: flex; flex-direction: column; gap: 16px; }
  h1 { margin: 0; font-size: 26px; line-height: 1.25; font-weight: 650; letter-spacing: -0.01em; text-wrap: balance; }
  p { margin: 0; color: var(--quiet); }
  .small { font-size: 14px; }
  label { display: grid; gap: 6px; font-size: 15px; }
  a.primary { display: grid; place-items: center; text-decoration: none; }
  .secondary { min-height: 44px; }
  .links { display: flex; flex-wrap: wrap; gap: 0 20px; }
  .link { min-height: 44px; color: var(--quiet); text-align: left; text-decoration: underline; text-underline-offset: 3px; }
  form > .link { margin-top: -8px; }
  .address { color: var(--ink); overflow-wrap: anywhere; }
  .code { font-size: 20px; letter-spacing: 0.2em; font-variant-numeric: tabular-nums; }
  .check { display: flex; align-items: center; gap: 8px; }
  .check input { width: 18px; height: 18px; margin: 0; accent-color: var(--marigold); }
  ul { margin: 0; padding: 0; list-style: none; display: grid; gap: 10px; }
  li { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
  li span { min-width: 0; overflow-wrap: anywhere; }
  li button { flex: none; }
  small { display: block; font-size: 13px; color: var(--quiet); }
  .error { color: var(--danger); }
  .big { font-size: 40px; line-height: 1.1; letter-spacing: -0.03em; }
  .about { text-wrap: balance; }
  .brand { display: none; }
  @media (min-width: 900px) {
    .branded { grid-template-columns: 1fr 1fr; padding: 0; }
    .branded form { width: min(100% - 96px, clamp(420px, 27vw, 620px)); padding: 48px 0; gap: 1.1em; font-size: clamp(18px, 1.15vw, 26px); }
    .branded form > img { display: none; }
    .branded h1 { font-size: 1.9em; }
    /* The name is on the yellow side already. */
    .branded .name { position: absolute; clip-path: inset(50%); }
    .branded .about { margin-bottom: 0.4em; font-size: 1.6em; line-height: 1.25; color: var(--ink); }
    .branded label { font-size: 0.9em; }
    .branded .small { font-size: 0.85em; }
    .branded form > :is(.primary, .secondary), .branded .field { min-height: 3em; }
    .brand { position: relative; place-self: stretch; display: flex; flex-direction: column; justify-content: space-between; isolation: isolate; padding: 3vw 4vw; background: var(--marigold); color: var(--on-marigold); font-size: 9.6vw; line-height: 1; font-weight: 700; letter-spacing: -0.05em; }
    /* Its background is the same yellow, so only the house is visible. */
    .brand img { width: 1.5em; margin: -0.2em 0 0 -0.2em; }
    .brand::before { content: ""; position: absolute; inset: 0; z-index: -1; background: #dd9c0e; mask: url("/staff.svg") center/cover no-repeat; }
  }
  @media (hover: hover) { .link:hover { color: var(--ink); } }
</style>
