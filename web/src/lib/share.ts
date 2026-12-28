import { key } from "./account";
import { api, ApiError, CLOUD, server } from "./api";
import { Notes, shareKey } from "./crypto";
import { parsePlace, type Place } from "./geo";
import { Guest, type Shared } from "./guest.svelte";
import type { Kind } from "./linked";
import { VisitedPoll, type View } from "./polls.svelte";
import type { FileInfo, Message } from "./types";

/**
 * Public links to files and locations. The address is /s/<token>#<key>. Browsers never send what is after the #, so the
 * server finds it and can't read it. Revoking makes it forget the token.
 */
export interface Share {
  token: string;
  /** Empty when the link leads to a note, which is a location, a checklist, a snippet or a poll. */
  file_id: string;
  message_id: string;
  created_at: number;
  /** Only for a checklist and a snippet. */
  list?: Kind | null;
  /** Only for a poll. */
  poll?: Kind | null;
}

export const listShares = () => api<Share[]>("GET", "/api/shares");
export const pathOf = (s: Pick<Share, "file_id" | "message_id">) => (s.file_id ? `/api/files/${s.file_id}/share` : `/api/messages/${s.message_id}/share`);
export const revokeShare = (s: Pick<Share, "file_id" | "message_id">) => api("DELETE", pathOf(s));

export type Shareable = FileInfo | Message;
const isFile = (x: Shareable): x is FileInfo => "key" in x;
const keyFor = (x: Shareable) => (isFile(x) ? x.key : shareKey(key, x.id));
export const idsOf = (x: Shareable) => (isFile(x) ? { file_id: x.id, message_id: "" } : { file_id: "", message_id: x.id });

export const shareLink = (x: Shareable, token: string) => `${server.url || location.origin}/s/${token}#${keyFor(x)}`;

/** What it leads to is encrypted like a note, only with the key in the link. */
export async function createShare(x: Shareable) {
  const place = isFile(x) ? null : parsePlace(x.body);
  const content = isFile(x) ? { body: "", files: [x] } : { body: x.body, files: [] };
  const body = { data: new Notes(keyFor(x)).seal("share", content), ...(place?.live && { until: place.live }) };
  try {
    return (await api<{ token: string }>("PUT", pathOf(idsOf(x)), body)).token;
  } catch (e) {
    if (place && e instanceof ApiError && e.status === 405) throw new ApiError(405, "Your server is too old for links to locations. Update it first.");
    throw e;
  }
}

/** For whoever got the link. Throws something else than ApiError and TypeError when the key is wrong. */
export async function openShare(token: string, key: string): Promise<{ file?: FileInfo; guest?: Guest; poll?: VisitedPoll; body: string; data: string; report?: string }> {
  // The cloud also says where to write about illegal files.
  const poll = new VisitedPoll(token, key); // it knows whether this browser has voted
  const shared = await api<{ report?: string } & ({ data: string } | Shared | { poll: View })>("GET", `/api/shares/${token}?voter=${poll.voter}`);
  if ("poll" in shared) return { poll: poll.first(shared.poll), body: "", data: shared.poll.data, report: shared.report };
  const { data, report } = shared;
  if ("version" in shared) return { guest: new Guest(token, key, shared), body: "", data, report };
  const { body, files } = new Notes(key).open("share", data);
  return { file: files[0] && { ...files[0], key }, body, data, report };
}

/** Null for anything that isn't newer, so a server can't show an old place again. */
export function openPosition(notes: Notes, data: string, before?: Place | null): Place | null {
  try {
    const p = parsePlace(notes.open("live", data).trim());
    return p?.live && p.at! > (before?.at ?? 0) ? p : null;
  } catch {
    return null;
  }
}

/** What changes behind a link, for as long as the page is open. A device only sends its positions while it is. */
export function followShare(token: string, got: (m: { live?: string; list?: Shared; poll?: View }) => void, over: () => void, voter = "") {
  let connection: WebSocket | EventSource;
  let [timer, again, closed] = [0, 0, false];
  let still = "watch";
  const heard = ({ data }: MessageEvent) => {
    if (data === "pong") return;
    const m = JSON.parse(data);
    if (m.list || m.poll) still = "ping"; // nobody has to send anything for them
    if (m.live || m.list || m.poll) got(m);
    if (m.over) (stop(), over());
  };
  const lost = () => {
    connection.close();
    clearInterval(timer);
    if (closed) return;
    // The connection doesn't say why it ended, but any other request does.
    again = window.setTimeout(() => api("GET", `/api/shares/${token}?voter=${voter}`).then(connect, (e) => (e instanceof ApiError && e.status === 404 ? (stop(), over()) : lost())), 5000);
  };
  function connect() {
    if (closed) return;
    const path = `/api/shares/${token}/live${voter && `?voter=${voter}`}`;
    if (location.origin === CLOUD) {
      const ws = (connection = new WebSocket(location.origin.replace(/^http/, "ws") + path));
      timer = window.setInterval(() => ws.readyState === ws.OPEN && ws.send(still), 30_000);
      ws.onclose = lost;
    } else {
      const events = (connection = new EventSource(path));
      events.onerror = () => events.readyState === events.CLOSED && lost(); // otherwise it connects again by itself
    }
    connection.onmessage = heard;
  }
  function stop() {
    closed = true;
    clearInterval(timer);
    clearTimeout(again);
    connection.close();
  }
  connect();
  return stop;
}
