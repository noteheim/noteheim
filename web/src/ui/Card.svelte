<script module lang="ts">
  /** The reader comes with the first snippet. Until then its text is there without the marks drawn, in the same space. */
  let Markdown = $state.raw<typeof import("./Markdown.svelte").default>();
</script>

<script lang="ts">
  import { toggle, type Snippet } from "../lib/snippet";
  import { matches, split } from "../lib/text";

  /** A snippet in the chat: its title and how it starts, or the place that the search has found. */
  let { snippet, search = "", open, change }: { snippet: Snippet; search?: string; open: () => void; change: (text: string) => void } = $props();
  if (!Markdown) void import("./Markdown.svelte").then((m) => (Markdown = m.default));

  /** The chat stays fast, no matter how long the text is. */
  const START = 1500;
  const from = $derived.by(() => {
    const found = search ? (matches(snippet.text, search)[0]?.[0] ?? 0) : 0;
    return found < 300 ? 0 : snippet.text.lastIndexOf("\n", found) + 1;
  });
  const shown = $derived.by(() => {
    const part = snippet.text.slice(from, from + START);
    return from + START < snippet.text.length ? part.slice(0, part.lastIndexOf("\n") + 1 || START) : part;
  });
  let more = $state(false);
  const measure = (el: HTMLElement) => {
    void [shown, Markdown];
    const size = new ResizeObserver(() => (more = el.scrollHeight > el.clientHeight + 4 || shown.length < snippet.text.length));
    size.observe(el.firstElementChild ?? el);
    return () => size.disconnect();
  };
  /** Not after a word was selected, and links and boxes do something else. */
  const click = (e: MouseEvent) => !(e.target as Element).closest("a, input") && !String(getSelection()) && open();
</script>

<!-- The button under it does the same for a keyboard. -->
<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="card" onclick={click}>
  {#if snippet.title}<strong>{#each split(snippet.title, search) as piece, i}{#if i % 2}<mark>{piece}</mark>{:else}{piece}{/if}{/each}</strong>{/if}
  {#if shown.trim()}
    <div class={["start", { more }]} {@attach measure}>
      {#if Markdown}<Markdown text={shown} {search} buttons={false} tick={(at) => change(toggle(snippet.text, from + at))} />{:else}<div class="plain">{shown}</div>{/if}
    </div>
  {/if}
</div>

<style>
  .card { --code: var(--note-code); --quiet: var(--quiet-on-note); --line: color-mix(in srgb, var(--ink) 14%, transparent); cursor: pointer; }
  strong { display: block; margin: 1px 0 4px; font-size: 18px; line-height: 1.3; font-weight: 650; }
  .start { max-height: 230px; overflow: hidden; font-size: 15px; }
  .more { mask-image: linear-gradient(#000 calc(100% - 56px), transparent); }
  .plain { white-space: pre-wrap; line-height: 1.55; }
</style>
