<script lang="ts">
  import { key as current, setKey, type SignedIn } from "../lib/account";
  import { api, isDesktop, server } from "../lib/api";
  import { checkForUpdate } from "../lib/platform";
  import "../lib/linked";
  import { resumeLive } from "../lib/live.svelte";
  import { transcribeAll } from "../lib/speech.svelte";
  import { store } from "../lib/store.svelte";
  import { moveToOutbox, setSignedOutHandler, start, stop } from "../lib/sync";
  import type { Me } from "../lib/types";
  import { ui } from "../lib/ui.svelte";
  import Ask from "./Ask.svelte";
  import Main from "./Main.svelte";
  import SignIn from "./SignIn.svelte";

  /** An open dialog covers everything outside of it, so the toast has to be inside. */
  const onTop = (el: HTMLElement) => void [...document.querySelectorAll("dialog[open]")].at(-1)?.append(el);

  let signIn = $state(!store.me || !(current || store.local));

  async function boot() {
    if (signIn || !store.me) return;
    await store.load();
    void start(store.me);
    void resumeLive();
    void transcribeAll();
    if (store.local) return;
    // Renews the cookie and picks up a changed name. Not needed to show anything. In the cloud every request counts, so
    // there it's once a day. A name can't change there, and the plan comes with the live changes.
    const today = `${store.me.id} ${new Date().toDateString()}`;
    if (server.cloud && localStorage.getItem("renewed") === today) return;
    void api<Me>("GET", "/api/me").then((me) => ((store.me = me), localStorage.setItem("renewed", today)), () => {});
  }
  void boot();
  if (isDesktop) {
    void checkForUpdate();
    setInterval(checkForUpdate, 86400_000);
  }

  setSignedOutHandler(() => {
    // Local data stays until someone signs in, so unsent messages survive an expired session.
    signIn = true;
    ui.say("Please sign in again");
  });

  async function signedIn({ me, key }: SignedIn) {
    // Another account must never see, or send, what the previous one left on this device.
    // Only notes from before there was a server come along.
    if (store.local) {
      await moveToOutbox().catch(async (e) => {
        await api("POST", "/api/logout").catch(() => {});
        throw e;
      });
      // The id alone doesn't say it, every server has an account number 1.
    } else if (store.me && (store.me.id !== me.id || (current && current !== key))) await stop();
    setKey(key);
    signIn = false;
    store.me = me;
    await store.load();
    await start(me);
    store.snapshot();
  }
</script>

{#if signIn}
  <SignIn done={signedIn} back={() => (signIn = false)} />
{:else}
  <Main signedOut={() => (signIn = true)} />
{/if}
{#if ui.asking}<Ask {...ui.asking} />{/if}
{#if ui.toast}{#key ui.toast}<div class="toast" role="status" {@attach onTop}>{ui.toast}</div>{/key}{/if}

<style>
  .toast {
    position: fixed; left: 50%; bottom: calc(84px + env(safe-area-inset-bottom)); translate: -50% 0; z-index: 30;
    max-width: calc(100% - 32px); padding: 10px 16px; border-radius: 10px; background: #1c2326; color: #fff; font-size: 15px; width: max-content; animation: rise 0.2s cubic-bezier(0.2, 0.9, 0.3, 1);
  }
</style>
