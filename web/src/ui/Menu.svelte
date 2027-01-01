<script lang="ts">
  import { isVideo, isVisual } from "../lib/media";
  import { canOpen, copyImage, open, save } from "../lib/files";
  import { copy } from "../lib/platform";
  import { coordinates, isLive, mapsLink, readable } from "../lib/geo";
  import { current, stopLive } from "../lib/live.svelte";
  import { formatList, parseList, tidy, type Row } from "../lib/list";
  import { parsePoll } from "../lib/poll";
  import { formatSnippet, isLong, parseSnippet, toSnippet } from "../lib/snippet";
  import { trimLink } from "../lib/text";
  import { speech, startTranscript, stopTranscript } from "../lib/speech.svelte";
  import type { Shareable } from "../lib/linked";
  import { store } from "../lib/store.svelte";
  import { archive, editList, pin, remove } from "../lib/outbox";
  import type { FileInfo, Message } from "../lib/types";
  import { ui } from "../lib/ui.svelte";
  import Popup, { type Item } from "./Popup.svelte";

  let { message, file, x, y }: { message: Message; file?: FileInfo; x: number; y: number } = $props();

  const items = $derived.by(() => {
    // Constants, because the actions run after the menu has closed and its props are gone.
    const m = message;
    const target = file ?? (m.files.length === 1 ? m.files[0] : undefined);
    const sent = !store.pending(m.id);
    const [link] = (/https?:\/\/[^\s<>"]+/i.exec(m.body) ?? []).map(trimLink);
    const list: Item[] = [];
    const place = current(m);
    const checks = m.files.length ? null : parseList(m.body);
    const poll = !m.files.length && !!parsePoll(m.body);
    const snippet = m.files.length ? null : parseSnippet(m.body);
    const say = async (s: string) => (await copy(s), ui.say("Copied"));
    const share = (x: Shareable) => list.push(["link", "Public link", () => (store.me?.plan === "free" ? (ui.plans = "links") : (ui.sharing = x))]);
    if (place) {
      if (isLive(place)) list.push(["stop", "Stop sharing", () => stopLive(m.id, m.body)]);
      list.push(["copy", "Copy coordinates", () => say(coordinates(place))], ["pin", "Copy maps link", () => say(mapsLink(place))]);
    } else if (m.body) list.push(["copy", link === m.body ? "Copy link" : "Copy text", () => say(poll ? readable(m.body) : m.body)]);
    if (link && link !== m.body && !snippet) list.push(["copy", "Copy link", () => say(link)]);
    const there = sent && target && !store.removed.has(target.id);
    if (there) {
      if (isVisual(target) && !isVideo(target) && navigator.clipboard && "ClipboardItem" in window)
        list.push(["copy", "Copy image", () => copyImage(target).then(() => ui.say("Copied"), () => ui.say("This image can't be copied. Save it instead."))]);
      if (canOpen(target) && !isVisual(target)) list.push(["file", "Open", () => open(target)]);
      list.push(["download", "Save file", () => save(target)]);
      if (speech.working[m.id] !== undefined) list.push(["stop", "Stop transcribing", () => stopTranscript(m.id)]);
      // A bigger one is hours long, and all of the sound has to fit into the memory.
      else if (!m.body && target.mime.startsWith("audio/") && target.size < 100e6)
        list.push(["text", "Transcribe", () => (speech.langs.length ? startTranscript(m.id, target) : (ui.settings = "speech"))]);
      if (!store.local) share(target);
    }
    if (sent && place && (!place.live || isLive(place)) && !store.local) share(m);
    if (sent && m.files.length > 1) list.push(["download", `Save all ${m.files.length} files`, async () => {
      for (const f of m.files) (await save(f), await new Promise((r) => setTimeout(r, 300))); // browsers drop downloads started together
    }]);
    // The one to look is free in the cloud, and both of a poll. Not `sent`, or the menu would change under the pointer after a tick.
    if (m.seq && (checks || snippet || poll) && !store.local) list.push(["link", "Public link", () => (ui.sharing = m)]);
    if (poll) {
      if (m.seq && !store.local) list.push(["close", "Delete options", () => (ui.pruning = m.id)]);
    } else if (checks) {
      const change = (rows: Row[]) => editList(m.id, m.body, formatList(tidy({ ...checks, rows })));
      list.push(["edit", "Edit", () => ui.openList({ id: m.id })]);
      if (checks.rows.some((r) => r.done)) list.push(
        ["square", "Untick all", () => change(checks.rows.map((r) => ({ ...r, done: r.done && false })))],
        ["checklist", "Delete ticked items", async () => (await ui.ask("Delete the ticked items?", "Delete")) && change(checks.rows.filter((r) => !r.done))],
      );
    } else if (snippet) list.push(["edit", "Edit", () => ui.openSnippet({ id: m.id, write: true })]);
    else if (!place && (m.body || m.files.length)) list.push(["edit", m.body ? "Edit" : "Add a caption", () => (ui.editing = m)]);
    if (!m.files.length && !place && !checks && !snippet && !poll && isLong(m.body)) list.push(["snippet", "Turn into a snippet", () => {
      editList(m.id, m.body, formatSnippet(toSnippet(m.body)));
      ui.openSnippet({ id: m.id, write: true });
    }]);
    if (!m.archived_at) list.push(["tack", m.pinned_at ? "Unpin" : "Pin", () => pin(m.id, !m.pinned_at)]);
    list.push(["bell", m.remind_at && m.remind_at > Date.now() ? "Change reminder" : "Remind me", () => (ui.reminding = m)]);
    list.push(["select", "Select", () => ui.toggle(m.id)]);
    list.push(m.archived_at ? ["unarchive", "Unarchive", () => archive([m.id], false)] : ["archive", "Archive", () => archive([m.id], true)]);
    list.push(["trash", "Delete", async () => (await ui.ask(`Delete this message${store.local ? "" : " on all your devices"}?`, "Delete")) && remove(m.id), true]);
    return list;
  });
</script>

<Popup {items} {x} {y} close={() => (ui.menu = null)} />
