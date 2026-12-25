import { store } from "./store.svelte";
import { ui } from "./ui.svelte";

/** What the cloud counts for fair use. `service`: all accounts together have used up what Cloudflare allows in a day. */
export type Kind = "changes" | "uploads" | "opens" | "requests" | "service";

const DAY = 24 * 3600_000;

/** Nothing is left when `left` is 0. */
export function limitText(kind: Kind, left: number, until: number, waiting: number) {
  const month = until - Date.now() > DAY;
  const then = month ? new Date(until).toLocaleDateString([], { day: "numeric", month: "long" }) : new Date(until).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  const [today, period] = month ? ["this month", "month"] : ["today", "day"];
  switch (kind) {
    case "changes":
      return left
        ? `You're on a roll ${today}! About ${left} more notes will sync, the rest after ${then}.`
        : `That's a lot of notes for one ${period}. New ones are safe on this device and sync by themselves after ${then}.`;
    case "uploads":
      if (left) return `You've added a lot of files ${today}. About ${left} more will upload, the rest after ${then}.`;
      return `Enough uploads for one ${period}. ${waiting > 1 ? `The remaining ${waiting} files go` : "The rest goes"} out by ${waiting > 1 ? "themselves" : "itself"} after ${then}.`;
    case "opens":
      return left
        ? `You've been through a lot of files ${today}. About ${left} more will open, the rest after ${then}.`
        : `No more new files until ${then}. Your notes and the pictures already on this device still work.`;
    case "requests":
      return `That's a lot for one ${period}. Your notes are safe on this device and sync by themselves after ${then}.`;
    case "service":
      return `Noteheim is having a busy day, and it's not you. Your notes are safe on this device and sync by themselves after ${then}.`;
  }
}

/** Says it once a day, not for every note that has to wait. */
export function warn(kind: Kind, left: number, until: number) {
  const [key, today] = [`${kind} ${left ? "soon" : "now"}`, new Date().toDateString()];
  const said = JSON.parse(localStorage.getItem("said") ?? "{}");
  if (said[key] === today) return;
  localStorage.setItem("said", JSON.stringify({ ...said, [key]: today }));
  ui.say(limitText(kind, left, until, store.outbox.flatMap((o) => o.files).length), 12_000);
}
