import { merge, parseList, plain } from "./list";
import { parsePoll } from "./poll";
import { isSnippet, mergeText, parseSnippet, unmarked } from "./snippet";
import type { Notes } from "./crypto";
import type { Message, Op } from "./types";

/**
 * A location is a note that says nothing but a geo: address (RFC 5870), so that apps from before still show and keep it.
 * A live one also has when it ends, and since when the device is there: geo:48.14861,17.10770;u=12;live=…;at=…
 */
export interface Place {
  lat: number;
  lon: number;
  /** How far off it can be, in metres. */
  acc: number | null;
  /** Until when it is shared live, in ms. */
  live?: number;
  at?: number;
}

const GEO = /^geo:(-?\d{1,2}(?:\.\d{1,10})?),(-?\d{1,3}(?:\.\d{1,10})?)(?:;u=(\d{1,8}))?(?:;live=(\d{13});at=(\d{13}))?$/;

export function parsePlace(body: string): Place | null {
  const [, lat, lon, acc, live, at] = GEO.exec(body) ?? [];
  if (!lat || Math.abs(+lat) > 90 || Math.abs(+lon) > 180) return null;
  return { lat: +lat, lon: +lon, acc: acc ? +acc : null, ...(live && { live: +live, at: +at }) };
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

/** Five digits are about a metre. */
export const formatPlace = ({ lat, lon, acc, live, at }: Place) =>
  `geo:${lat.toFixed(5)},${lon.toFixed(5)}${acc === null ? "" : `;u=${Math.min(Math.ceil(acc), 99_999_999)}`}${live ? `;live=${live};at=${at}` : ""}`;

export const coordinates = (p: Place) => `${p.lat.toFixed(5)}, ${p.lon.toFixed(5)}`;
/** Opens the maps app on phones, and works for people without one. */
export const mapsLink = (p: Place) => `https://www.google.com/maps/search/?api=1&query=${p.lat.toFixed(5)},${p.lon.toFixed(5)}`;

/** What a note says where there is no map, no checkbox and no poll: in the search, in reminders and when several are copied. */
export const readable = (body: string) => {
  const p = parsePlace(body);
  if (p) return `${p.live ? "Live location" : "Location"} ${coordinates(p)}`;
  if (parsePoll(body)) return body.slice(0, body.lastIndexOf("\n"));
  const snippet = parseSnippet(body);
  if (snippet) return `${snippet.title}\n${unmarked(snippet.text)}`.trim();
  const list = parseList(body);
  return list ? plain(list) : body;
};

/** What a reminder says about a note. */
export const summary = (m: Pick<Message, "body" | "files" | "preview">) => (m.preview?.title || readable(m.body) || m.files.map((f) => f.name).join(", ")).slice(0, 300);

/** In metres. Good enough for the distances somebody moves in half a minute. */
export function distance(a: Place, b: Place) {
  const rad = Math.PI / 180;
  const x = (((b.lon - a.lon + 540) % 360) - 180) * rad * Math.cos(((a.lat + b.lat) / 2) * rad);
  return Math.hypot(x, (b.lat - a.lat) * rad) * 6_371_000;
}

/** Further than the position can be off, so standing still isn't a move. */
export const moved = (a: Place, b: Place) => distance(a, b) > Math.max(10, a.acc ?? 0, b.acc ?? 0);

/** "12 m", "1.4 km" */
export const metres = (m: number) => (m < 1000 ? `${Math.ceil(m)} m` : `${(m / 1000).toFixed(m < 10_000 ? 1 : 0)} km`);

/** Whether somebody shares it right now. */
export const isLive = (p: Place | null, now = Date.now()) => !!p?.live && p.live > now;

/** What the note says after a change. A quiet one only fills an empty note or moves a live location. Everything that somebody has written is merged, with checklists by item. */
export function written(body: string, o: Op) {
  if (o.kind !== "edit") return body;
  if (o.base !== undefined) return o.quiet || isSnippet(body) ? merge(o.base, o.body, body) : mergeText(o.base, o.body, body);
  return o.quiet && body && !parsePlace(body)?.live ? body : o.body;
}
