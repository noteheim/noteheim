<script lang="ts">
  import { formatPlace, metres, parsePlace, type Place } from "../lib/geo";
  import { startLive } from "../lib/live.svelte";
  import { isDesktop } from "../lib/api";
  import { locate } from "../lib/platform";
  import { store } from "../lib/store.svelte";
  import { send } from "../lib/outbox";
  import { ui } from "../lib/ui.svelte";
  import Map from "./Map.svelte";

  /** Where this device is, and whether to send it once or for a while. */
  let dialog: HTMLDialogElement;
  let place = $state.raw<Place | null>(null);
  /** Where the pin was put instead. */
  let chosen = $state.raw<Place | null>(null);
  let zoom = $state<number>();
  let failed = $state("");
  let again = $state(0);

  // Followed while the question is open, because the first position is often the worst.
  $effect(() => {
    void again;
    failed = "";
    return locate((fix) => ((place = fix), (failed = "")), (text) => !place && (failed = text));
  });

  function pin() {
    send(formatPlace(chosen ?? place!));
    dialog.close();
  }
  /** For when the device doesn't know where it is. */
  function choose() {
    const last = store.visible.map((m) => parsePlace(m.body)).findLast((p) => p);
    zoom = last ? 13 : 1;
    // Nobody is asked where this is, but the clock says which part of the world it could be.
    chosen = last ? { lat: last.lat, lon: last.lon, acc: null } : { lat: 30, lon: -new Date().getTimezoneOffset() / 4, acc: null };
  }
  function live(minutes: number) {
    if (minutes > 60 && store.me?.plan === "free") return void (ui.plans = "live");
    startLive(place!, minutes * 60_000);
    dialog.close();
  }

  const open = (d: HTMLDialogElement) => ((dialog = d), d.showModal());
</script>

<dialog aria-labelledby="locate-title" {@attach open} onclose={() => (ui.locating = false)} onpointerdown={(e) => e.target === dialog && dialog.close()}>
  <form method="dialog">
    <h1 id="locate-title">Location</h1>
    <div class="map">{#if chosen ?? place}<Map place={(chosen ?? place)!} move={(p) => (chosen = p)} bind:picked={zoom} />{:else if !failed}<p class="late" role="status">Finding your location…</p>{/if}
      {#if failed && !chosen}<p role="alert">{failed}</p>{/if}</div>
    {#if chosen && !place}<p>Move the map until the pin is on the right place</p>
    {:else if chosen}<p class="pin">You moved the pin <button type="button" onclick={() => ((chosen = null), (zoom = undefined))}>Put it back</button></p>
    {:else if place}<p class="pin">{#if place.acc}<span>Accurate to about {metres(place.acc)}</span>{/if}<span>Drag to adjust</span></p>{/if}
    {#if failed && !chosen}<button class="primary" type="button" onclick={() => again++}>Try again</button>
    {:else}<button class="primary" type="button" onclick={pin} disabled={!chosen && !place}>Send this location</button>{/if}
    {#if !chosen && !place}<button class="secondary" type="button" onclick={choose}>Choose on the map</button>{/if}
    <fieldset disabled={!place} aria-labelledby="locate-live">
      <h2 id="locate-live">Share live location for</h2>
      <button class="secondary" type="button" onclick={() => live(15)}>15 min</button>
      <button class="secondary" type="button" onclick={() => live(60)}>1 hour</button>
      <button class="secondary" type="button" onclick={() => live(480)}>8 hours</button>
      <p>{store.local ? "It is updated as you move" : "Your other devices see where you are, and so does anyone you give a public link to"}. It only works while Noteheim stays open {isDesktop ? "on this computer" : "here"}. It shares where you really are, not the pin.</p>
    </fieldset>
    <button class="secondary">Cancel</button>
  </form>
</dialog>

<style>
  dialog { width: min(100% - 32px, 440px); padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); overflow: hidden auto; }
  dialog::backdrop { background: rgb(10 14 16 / 0.5); }
  form { display: grid; gap: 12px; padding: 20px; }
  h1 { margin: 0; font-size: 20px; font-weight: 650; }
  p { margin: 0; font-size: 15px; color: var(--quiet); }
  .map { display: grid; min-height: 240px; align-items: center; margin: 0 -20px; background: var(--field); }
  .map > p { padding: 0 20px; text-align: center; text-wrap: balance; }
  .pin { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0 12px; min-height: 24px; }
  .pin button { min-height: 24px; color: var(--link); font-weight: 550; }
  fieldset { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; min-width: 0; margin: 0; padding: 12px 0 0; border: 0; border-top: 1px solid var(--line); }
  h2 { grid-column: 1 / -1; margin: 0; font-size: inherit; font-weight: 600; }
  fieldset p { grid-column: 1 / -1; font-size: 13px; }
  .primary, .secondary { min-height: 44px; }
</style>
