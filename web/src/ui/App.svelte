<script lang="ts">
  import { untrack } from "svelte";
  import { key as current, setKey, type SignedIn } from "../lib/account";
  import { api, isDesktop } from "../lib/api";
  import { checkForUpdate, shell } from "../lib/platform";
  import "../lib/linked";
  import { resumeLive } from "../lib/live.svelte";
  import { transcribeAll } from "../lib/speech.svelte";
  import { store } from "../lib/store.svelte";
  import { moveToOutbox } from "../lib/outbox";
  import { setSignedOutHandler, start, stop } from "../lib/sync";
  import type { Me } from "../lib/types";
  import { fade, move, onTop, ui } from "../lib/ui.svelte";
  import Ask from "./Ask.svelte";
  import Main from "./Main.svelte";
  import WindowButtons from "./WindowButtons.svelte";

  let signIn = $state(!store.me || !(current || store.local));

  // The chat and signing in take the whole window from each other.
  let before = untrack(() => signIn);
  $effect(() => {
    if (signIn !== before) move(document.getElementById("app")!, { opacity: [0, 1] }, 250);
    before = signIn;
  });

  async function boot() {
    if (signIn || !store.me) return;
    await store.load();
    void start(store.me);
    void resumeLive();
    void transcribeAll();
    if (store.local) return;
    // Renews the cookie, once a day. What changes in the account comes with the notes.
    const today = `${store.me.id} ${new Date().toDateString()}`;
    if (localStorage.getItem("renewed") === today) return;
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

{#if shell === "windows"}<WindowButtons />{/if}
{#if signIn}
  {#await import("./SignIn.svelte") then { default: SignIn }}<SignIn done={signedIn} back={() => (signIn = false)} />{/await}
{:else}
  <Main signedOut={() => (signIn = true)} />
{/if}
<!-- With a key, or the next one would get a dialog that is still closing. -->
{#key ui.asking}{#if ui.asking}<Ask {...ui.asking} />{/if}{/key}
<!-- Always there, so that the last toast can fade. -->
<div class="toasts" {@attach (el) => void ((ui.toast || ui.rung.length) && onTop(el))}>
  {#each ui.rung as r (r)}<div class="toast" role="status" out:fade>{r.text}</div>{/each}
  <!-- One place for both, while the old words fade and the new ones come. -->
  <div class="said">{#key ui.toast}{#if ui.toast}<div class="toast" role="status" out:fade>{ui.toast.text}</div>{/if}{/key}</div>
</div>

<style>
  .toasts {
    position: fixed; left: 50%; bottom: calc(84px + env(safe-area-inset-bottom)); translate: -50% 0; z-index: 30;
    width: max-content; max-width: calc(100% - 32px); max-height: 50vh; overflow-y: auto; display: flex; flex-direction: column; align-items: center; gap: 8px;
  }
  .toast {
    flex: none; max-width: 100%; padding: 10px 16px; border-radius: 10px; background: #1c2326; color: #fff; font-size: 15px; animation: rise 0.2s cubic-bezier(0.2, 0.9, 0.3, 1);
  }
  .said { flex: none; max-width: 100%; display: grid; justify-items: center; }
  .said > .toast { grid-area: 1 / 1; }
  .said:empty { display: none; }
</style>
