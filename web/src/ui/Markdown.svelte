<script lang="ts">
  import { untrack } from "svelte";
  import { parseMarkdown, safeLink, unescape, type Block, type Token } from "../lib/markdown";
  import { copy, openLink } from "../lib/platform";
  import { split } from "../lib/text";
  import Icon from "./Icon.svelte";

  /** A text in Markdown. `tick` gets the place of the letter between the brackets, and without it tasks can't be changed. */
  let { text, search = "", tick, buttons = true, start = 0 }: { text: string; search?: string; tick?: (at: number) => void; buttons?: boolean; /** The place that is shown first. */ start?: number } = $props();
  const blocks = $derived(parseMarkdown(text).filter((b) => b.token.type !== "space" && b.token.type !== "def"));

  /** A long text has thousands of blocks. The first part is there at once, and the others follow while the browser has nothing else to do. */
  const PART = 40;
  const parts = $derived(Array.from({ length: Math.ceil(blocks.length / PART) }, (_, i) => blocks.slice(i * PART, (i + 1) * PART)));
  const first = untrack(() => Math.max(0, parts.findLastIndex((p) => p[0].at <= start)));
  /** How many parts around the first one are there. */
  let reach = $state(1);
  const idle = window.requestIdleCallback ?? ((f: () => void) => setTimeout(f, 30)); // Safari
  $effect(() => {
    if (reach >= parts.length) return;
    let gone = false;
    idle(() => gone || (reach += 5));
    return () => (gone = true);
  });
  /** About as high as it is going to be, so that nothing moves. */
  const height = (part: Block[]) => part.reduce((sum, b) => sum + 14 + 27 * Math.max(b.token.raw.trim().split("\n").length, b.token.raw.length / 75), 0);

  /** Deeper than anybody reads, and a page can only be so deep. */
  const DEPTH = 24;

  let copied = $state("");
  let timer = 0;
  async function copyCode(code: string) {
    await copy(code);
    copied = code;
    clearTimeout(timer);
    timer = window.setTimeout(() => (copied = ""), 1500);
  }
  /** Which of the tasks in a block it is. They are drawn in the same order as they are in the text. */
  const place = (el: HTMLInputElement) => [...el.closest("[data-at]")!.querySelectorAll(".tick")].indexOf(el);
</script>

{#snippet marked(text: string)}{#each split(text, search) as piece, i}{#if i % 2}<mark>{piece}</mark>{:else}{piece}{/if}{/each}{/snippet}

{#snippet anchor(href: string, text: string, tokens: Token[], depth: number)}
  {const url = $derived(safeLink(href))}
  {#if url}<a href={url} title={url} target="_blank" rel="nofollow noopener noreferrer" onclick={(e) => openLink(e, url)}>{#if tokens.length}{@render inline(tokens, depth)}{:else}{@render marked(text || url)}{/if}</a>{:else if tokens.length}{@render inline(tokens, depth)}{:else}{@render marked(text)}{/if}
{/snippet}

{#snippet inline(tokens: Token[], depth: number, ticks: number[] = [])}
  {#each tokens as t}
    {#if depth > DEPTH}{t.raw}
    {:else if t.type === "strong"}<strong>{@render inline(t.tokens as Token[], depth + 1)}</strong>
    {:else if t.type === "em"}<em>{@render inline(t.tokens as Token[], depth + 1)}</em>
    {:else if t.type === "del"}<del>{@render inline(t.tokens as Token[], depth + 1)}</del>
    {:else if t.type === "codespan"}<code>{@render marked(t.text)}</code>
    {:else if t.type === "br"}<br />
    {:else if t.type === "link"}{@render anchor(t.href, t.text, t.tokens as Token[], depth + 1)}
    {:else if t.type === "image"}<!-- Loading it would tell its server who reads this. -->{@render anchor(t.href, t.text, [], depth + 1)}
    {:else if t.type === "checkbox"}{@render box(t.checked, ticks)}
    {:else if t.type === "text" && t.tokens}{@render inline(t.tokens as Token[], depth + 1, ticks)}
    {:else if t.type === "escape" || t.type === "html"}{@render marked(t.text)}
    {:else}{@render marked(unescape("text" in t ? t.text : t.raw))}{/if}
  {/each}
{/snippet}

{#snippet box(checked: boolean, ticks: number[])}<input class="tick" type="checkbox" {checked} disabled={!tick || !ticks.length} aria-label="Done"
  onchange={(e) => { const at = ticks[place(e.currentTarget)]; e.currentTarget.checked = checked; tick!(at); }} />{/snippet}

{#snippet block(t: Token, depth: number, ticks: number[])}
  {#if depth > DEPTH}<p>{t.raw}</p>
  {:else if t.type === "heading"}<svelte:element this={`h${Math.min(6, t.depth + 1)}`} class="h{t.depth}">{@render inline(t.tokens as Token[], depth)}</svelte:element>
  {:else if t.type === "paragraph"}<p>{@render inline(t.tokens as Token[], depth, ticks)}</p>
  {:else if t.type === "list"}
    <svelte:element this={t.ordered ? "ol" : "ul"} start={t.ordered ? Number(t.start) : undefined}>
      {#each t.items as item}
        <li class={{ task: item.task }}>{@render blocksOf(item.tokens as Token[], depth + 1, ticks)}</li>
      {/each}
    </svelte:element>
  {:else if t.type === "blockquote"}<blockquote>{@render blocksOf(t.tokens as Token[], depth + 1, ticks)}</blockquote>
  {:else if t.type === "code"}
    <div class="code">
      <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
      <pre tabindex={buttons ? 0 : undefined}><code>{@render marked(t.text)}</code></pre>
      {#if buttons}<button class="icon-button" aria-label="Copy code" title="Copy code" onclick={() => copyCode(t.text)}><Icon name={copied === t.text ? "check" : "copy"} size={18} /></button>{/if}
    </div>
  {:else if t.type === "table"}
    <div class="table"><table>
      <thead><tr>{#each t.header as cell}<th style:text-align={cell.align}>{@render inline(cell.tokens as Token[], depth)}</th>{/each}</tr></thead>
      <tbody>{#each t.rows as row}<tr>{#each row as cell}<td style:text-align={cell.align}>{@render inline(cell.tokens as Token[], depth)}</td>{/each}</tr>{/each}</tbody>
    </table></div>
  {:else if t.type === "hr"}<hr />
  {:else if t.type === "html"}<p class="raw">{@render marked(t.text.trimEnd())}</p>
  {:else if t.type === "text" || t.type === "checkbox"}<p class={{ raw: !("tokens" in t) }}>{@render inline([t], depth, ticks)}</p>
  {/if}
{/snippet}

<!-- In an item the box is next to the text and not above it. -->
{#snippet blocksOf(tokens: Token[], depth: number, ticks: number[])}
  {const lead = $derived(tokens.findIndex((t) => t.type !== "checkbox" && t.type !== "text"))}
  {const line = $derived(lead < 0 ? tokens : tokens.slice(0, lead))}
  {#if line.length}{@render inline(line, depth, ticks)}{/if}
  {#each lead < 0 ? [] : tokens.slice(lead) as t}{@render block(t, depth, ticks)}{/each}
{/snippet}

<div class="markdown">
  {#each parts as part, i}
    <div class={{ part: parts.length > 1 }} style:contain-intrinsic-size={parts.length > 1 ? `auto ${Math.round(height(part))}px` : undefined}>
      {#if Math.abs(i - first) <= reach}{#each part as b}<div class="block" data-at={b.at}>{@render block(b.token, 0, b.ticks)}</div>{/each}{/if}
    </div>
  {/each}
</div>

<style>
  .markdown { overflow-wrap: anywhere; line-height: 1.55; }
  /* Only what is on the screen is laid out. */
  .part { content-visibility: auto; }
  .block > :global(*) { margin: 0; }
  .block + .block, .part + .part { margin-top: 0.75em; }
  .markdown :is(h2, h3, h4, h5, h6) { margin: 0; line-height: 1.3; font-weight: 650; text-wrap: balance; }
  .block:has(> :global(:is(h2, h3))) { padding-top: 0.45em; }
  :first-child > .block:first-child { padding-top: 0; }
  .h1 { font-size: 1.4em; }
  .h2 { font-size: 1.22em; }
  .h3 { font-size: 1.08em; }
  .h4, .h5, .h6 { font-size: 1em; }
  .markdown :is(p, blockquote, ul, ol) { margin: 0; }
  li > :global(:is(p, blockquote, ul, ol, .code, .table)) + :global(:is(p, blockquote, .code, .table)), blockquote > :global(* + *) { margin-top: 0.6em; }
  .raw { white-space: pre-wrap; }
  ul, ol { padding-left: 1.6em; }
  li + li, li > :global(:is(ul, ol)) { margin-top: 0.2em; }
  li::marker { color: var(--quiet); }
  .task { position: relative; list-style: none; }
  .tick { position: absolute; left: -1.65em; top: calc(0.775em - 10px); }
  /* Easier to hit than it looks. */
  .tick::after { content: ""; position: absolute; inset: -5px -8px -5px -12px; }
  p .tick { left: -1.65em; }
  blockquote { padding: 1px 0 1px 14px; border-left: 3px solid var(--marigold); color: var(--quiet); }
  code, pre { font: 14px/1.5 ui-monospace, "SF Mono", Menlo, Consolas, monospace; }
  code { padding: 2px 5px; border-radius: 5px; background: var(--code, var(--field)); }
  .code { position: relative; }
  pre { margin: 0; padding: 12px 14px; border-radius: 10px; background: var(--code, var(--field)); overflow-x: auto; overflow-wrap: normal; tab-size: 4; }
  pre code { padding: 0; background: none; }
  .code .icon-button { position: absolute; top: 2px; right: 2px; background: var(--code, var(--field)); }
  @media (hover: hover) { .code .icon-button { opacity: 0; } .code:hover .icon-button, .code .icon-button:focus-visible { opacity: 1; } }
  .table { overflow-x: auto; overflow-wrap: normal; }
  table { border-collapse: collapse; font-size: 15px; }
  th, td { padding: 7px 12px; border: 1px solid var(--line); text-align: left; vertical-align: top; }
  th { font-weight: 600; background: color-mix(in srgb, var(--ink) 4%, transparent); }
  hr { height: 1px; border: 0; background: var(--line); }
</style>
