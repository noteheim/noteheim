<script lang="ts">
  import { openLink } from "../lib/platform";
  import { parse, split } from "../lib/text";

  /** Text with its links and code. `search` is what to highlight in it. */
  let { text, search = "" }: { text: string; search?: string } = $props();
  const parts = $derived(parse(text));
</script>

{#snippet marked(text: string)}{#each split(text, search) as piece, i}{#if i % 2}<mark>{piece}</mark>{:else}{piece}{/if}{/each}{/snippet}
{#each parts as p}{#if p.kind === "link"}<a href={p.url} target="_blank" rel="noopener noreferrer" onclick={(e) => openLink(e, p.url)}>{@render marked(p.text)}</a>{:else if p.kind === "code"}<code>{@render marked(p.text)}</code>{:else if p.kind === "block"}<pre>{@render marked(p.text)}</pre>{:else}{@render marked(p.text)}{/if}{/each}

<style>
  code, pre { font: 14px/1.45 ui-monospace, "SF Mono", Menlo, Consolas, monospace; background: var(--note-code); border-radius: 5px; }
  code { padding: 1px 4px; }
  pre { margin: 4px 0; padding: 8px 10px; white-space: pre-wrap; }
</style>
