<script lang="ts">
  import type { Snippet } from "svelte";
  import { ownPoll } from "../lib/ownpoll";
  import type { NewPoll } from "../lib/poll";
  import { store } from "../lib/store.svelte";
  import { ui } from "../lib/ui.svelte";
  import Poll from "./Poll.svelte";

  /** A poll in the chat. */
  let { id, asked, search, end }: { id: string; asked: NewPoll; search: string; end: Snippet } = $props();
  const poll = $derived(ownPoll(id, asked));
  let onScreen = $state(false);
  function notice(el: Element) {
    const screen = new IntersectionObserver((e) => (onScreen = e.at(-1)!.isIntersecting));
    screen.observe(el);
    return () => screen.disconnect();
  }
  $effect(() => {
    void store.connection;
    if (onScreen && !store.pending(id)) poll.seen();
  });
</script>

<div {@attach notice}><Poll {poll} owner votes={!store.local} {search} pruning={ui.pruning === id} {end} /></div>
