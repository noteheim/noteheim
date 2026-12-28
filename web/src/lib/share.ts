import { api, ApiError } from "./api";
import { Notes } from "./crypto";
import { Guest, type Shared } from "./guest.svelte";
import { VisitedPoll, type View } from "./polls.svelte";
import type { FileInfo } from "./types";

/** The other side of the links in linked.ts, for whoever got one. */

/** Throws something else than ApiError and TypeError when the key is wrong. */
export async function openShare(token: string, key: string): Promise<{ file?: FileInfo; guest?: Guest; poll?: VisitedPoll; body: string; data: string; report?: string }> {
  // The cloud also says where to write about illegal files.
  const poll = new VisitedPoll(token, key); // it knows whether this browser has voted
  const shared = await api<{ report?: string } & ({ data: string } | Shared | { poll: View })>("GET", `/api/shared/${token}?voter=${poll.voter}`);
  if ("poll" in shared) return { poll: poll.first(shared.poll), body: "", data: shared.poll.data, report: shared.report };
  const { data, report } = shared;
  if ("version" in shared) return { guest: new Guest(token, key, shared), body: "", data, report };
  const { body, files } = new Notes(key).open("share", data);
  return { file: files[0] && { ...files[0], key }, body, data, report };
}

/** What changes behind a link, for as long as the page is open. A device only sends its positions while somebody says `watch`. */
export function followShare(token: string, say: "watch" | "ping", got: (m: { live?: string; list?: Shared; poll?: View }) => void, over: () => void, voter = "") {
  const query = voter && `?voter=${voter}`;
  let ws: WebSocket;
  let [timer, again, closed] = [0, 0, false];
  const lost = (wait = 5000) => {
    clearInterval(timer);
    if (closed) return;
    // The connection doesn't say why it ended, but any other request does.
    again = window.setTimeout(() => api("GET", `/api/shared/${token}${query}`).then(connect, (e) => (e instanceof ApiError && e.status === 404 ? (stop(), over()) : lost())), wait);
  };
  function connect() {
    if (closed) return;
    ws = new WebSocket(`${location.origin.replace(/^http/, "ws")}/api/shared/${token}/live${query}`);
    const speak = () => ws.readyState === ws.OPEN && ws.send(say);
    if (say === "watch") ws.onopen = speak;
    timer = window.setInterval(speak, 30_000);
    ws.onclose = ({ code }) => lost(code === 4429 ? 60_000 : 5000); // too many visitors
    ws.onmessage = ({ data }) => {
      if (data === "pong") return;
      const m = JSON.parse(data);
      if (m.live || m.list || m.poll) got(m);
      if (m.over) (stop(), over());
    };
  }
  function stop() {
    closed = true;
    clearInterval(timer);
    clearTimeout(again);
    ws.close();
  }
  connect();
  return stop;
}
