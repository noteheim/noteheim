<script lang="ts">
  import { tick } from "svelte";
  import { formatPoll, NEW_OPTIONS, OPTION, QUESTION, type NewPoll } from "../lib/poll";
  import { store } from "../lib/store.svelte";
  import { send } from "../lib/outbox";
  import { grow, leave, ui } from "../lib/ui.svelte";
  import Icon from "./Icon.svelte";

  let question = $state("");
  let options = $state(["", ""]);
  let right = $state<number | null>(null);
  let on = $state({ anonymous: false, show: true, multiple: false, adding: false, revote: true, shuffle: false, quiz: false, limit: false });
  type Switch = keyof typeof on;
  const switches: [Switch, string, string][] = [
    ["anonymous", "Anonymous voting", "Nobody is asked for a name"],
    ["show", "Show who voted", "If off, people still give a name, but only you see it"],
    ["multiple", "Allow multiple answers", ""],
    ["adding", "Allow adding options", "Voters can write their own"],
    ["revote", "Allow revoting", "Voters can change their vote"],
    ["shuffle", "Shuffle options", "Everybody gets them in another order"],
    ["quiz", "Set correct answer", "It's shown after voting"],
    ["limit", "Limit duration", "Voting ends by itself"],
  ];
  /** What makes no sense together. With a correct answer nobody may vote again, because they know it by then. */
  const off = (s: Switch) => (s === "show" ? on.anonymous : on.quiz && (s === "multiple" || s === "adding" || s === "revote"));
  const is = (s: Switch) => on[s] && !off(s);

  const HOUR = 3600_000;
  const local = (t: number) => new Date(t - new Date(t).getTimezoneOffset() * 60_000).toISOString().slice(0, 16);
  let until = $state(local(Math.ceil(Date.now() / HOUR) * HOUR + 24 * HOUR));

  let dialog: HTMLDialogElement;
  let form: HTMLFormElement;
  const field = (i: number) => form.querySelectorAll<HTMLInputElement>(".option .field")[i];
  /** There is always an empty one at the end. */
  function typed() {
    if (options.at(-1)!.trim() && options.length < NEW_OPTIONS) options.push("");
  }
  function onkeydown(e: KeyboardEvent, i: number) {
    if (e.isComposing) return;
    if (e.key === "Enter" && !e.ctrlKey && !e.metaKey) {
      e.preventDefault();
      field(i + 1)?.focus();
    } else if (e.key === "Backspace" && !options[i] && options.length > 2) {
      e.preventDefault();
      drop(i);
      void tick().then(() => field(Math.max(0, i - 1)).focus());
    }
  }
  function drop(i: number) {
    options.splice(i, 1);
    if (right !== null && right >= i) right = right === i ? null : right - 1;
    typed();
  }
  /** Several lines become several options. */
  function onpaste(e: ClipboardEvent, i: number) {
    const lines = (e.clipboardData?.getData("text/plain") ?? "").split("\n").map((l) => l.trim().slice(0, OPTION)).filter(Boolean);
    if (lines.length < 2) return;
    e.preventDefault();
    options.splice(i, options[i].trim() ? 0 : 1, ...lines);
    options = options.filter((o) => o.trim()).slice(0, NEW_OPTIONS);
    right = null;
    typed();
  }

  function onsubmit(e: SubmitEvent) {
    e.preventDefault();
    const filled = options.flatMap((o, i) => (o.trim() ? i : []));
    const poll: NewPoll = {
      question, options: filled.map((i) => options[i]), names: on.anonymous ? "none" : on.show ? "all" : "owner",
      multiple: is("multiple"), adding: is("adding"), revote: is("revote"), shuffle: on.shuffle,
      right: on.quiz ? filled.indexOf(right!) : null, until: on.limit ? new Date(until).getTime() : null,
    };
    const id = send(formatPoll(poll));
    dialog.close();
    ui.sharing = store.visible.find((m) => m.id === id) ?? null;
  }
  const open = (d: HTMLDialogElement) => ((dialog = d), d.showModal());
</script>

<dialog aria-labelledby="poll-title" {@attach open} out:leave|global onclose={() => (ui.poll = false)}>
  <form bind:this={form} {onsubmit}>
    <header>
      <h1 id="poll-title">New poll</h1>
      <button class="secondary" type="button" onclick={() => dialog.close()}>Cancel</button>
      <button class="primary">Create</button>
    </header>
    <div class="page">
      <!-- svelte-ignore a11y_autofocus -->
      <input class="field question" aria-label="Question" placeholder="Ask a question" maxlength={QUESTION} required pattern=".*\S.*" title="The question" autocomplete="off" autofocus bind:value={question}
        onkeydown={(e) => e.key === "Enter" && !e.isComposing && !e.ctrlKey && !e.metaKey && (e.preventDefault(), field(0).focus())} />
      <fieldset>
        <legend>Options</legend>
        {#each options as option, i}
          <div class="option">
            {#if on.quiz}<input class="tick" type="radio" name="right" aria-label="Option {i + 1} is correct" required disabled={!option.trim()} checked={right === i && !!option.trim()} onchange={() => (right = i)} />{/if}
            <input class="field" aria-label="Option {i + 1}" placeholder={i < 2 ? `Option ${i + 1}` : "Add an option"} maxlength={OPTION} required={i < 2} pattern=".*\S.*" title="An option" autocomplete="off"
              bind:value={options[i]} oninput={typed} onkeydown={(e) => onkeydown(e, i)} onpaste={(e) => onpaste(e, i)} />
            {#if options.length > 2 && option.trim()}<button class="icon-button" type="button" aria-label="Remove option {i + 1}" onclick={() => drop(i)}><Icon name="close" size={20} /></button>{/if}
          </div>
        {/each}
        {#if on.quiz}<p transition:grow>Mark the correct one.</p>{/if}
      </fieldset>
      <div class="switches">
        {#each switches as [s, title, text]}
          <button class="row" type="button" role="switch" aria-checked={is(s)} disabled={off(s)} onclick={() => (on[s] = !on[s])}>
            <span>{title}{#if text}<small>{text}</small>{/if}</span><span class="switch"></span>
          </button>
        {/each}
        {#if on.limit}<input class="field" transition:grow type="datetime-local" aria-label="End of the voting" required min={local(Date.now())} bind:value={until} />{/if}
      </div>
      <p>A poll can't be edited later. You can delete options.</p>
    </div>
  </form>
</dialog>

<style>
  dialog { --top: min(8dvh, 70px); width: min(100%, 460px); max-width: none; max-height: calc(100dvh - 2 * var(--top)); margin: var(--top) auto auto; padding: 0; border: 0; border-radius: 16px; background: var(--bar); color: var(--ink); overflow: hidden; }
  dialog, form { display: flex; flex-direction: column; }
  form { flex: auto; min-height: 0; }
  header { flex: none; display: flex; align-items: center; gap: 8px; padding: 12px 12px 10px 20px; }
  header button { min-height: 40px; }
  h1 { flex: 1; margin: 0; font-size: 20px; font-weight: 650; }
  .page { flex: auto; min-height: 0; overflow: hidden auto; overscroll-behavior: contain; display: grid; gap: 14px; padding: 4px 20px 20px; }
  .question { font-weight: 600; }
  fieldset { display: grid; gap: 8px; min-width: 0; margin: 0; padding: 0; border: 0; }
  legend { padding: 0 0 6px; font-size: 14px; color: var(--quiet); }
  .option { display: flex; align-items: center; gap: 10px; }
  .option .field { flex: 1; min-width: 0; }
  .option .icon-button { margin: 0 -8px 0 -6px; }
  .tick { --quiet-on-note: var(--quiet); }
  .tick:disabled { opacity: 0.4; }
  p { margin: 0; font-size: 14px; color: var(--quiet); }
  .switches { display: grid; }
  .row { display: flex; align-items: center; gap: 16px; min-height: 48px; margin: 0 -20px; padding: 6px 20px; text-align: left; }
  .row > :first-child { flex: 1; }
  .row:disabled { cursor: default; color: var(--quiet); }
  .row:focus-visible { outline-offset: -2px; }
  small { display: block; font-size: 13px; color: var(--quiet); }
  .switches .field { margin-top: 6px; }
  @media (hover: hover) { .row:hover:enabled { background: var(--field); } }
  @media (max-width: 600px) {
    /* The visible part of the screen, without the keyboard. */
    dialog { width: 100%; height: var(--height, 100dvh); max-height: none; margin: 0; border-radius: 0; padding-top: env(safe-area-inset-top); }
  }
</style>
