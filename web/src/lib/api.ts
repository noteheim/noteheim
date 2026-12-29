import type { Kind } from "./limits";

/** In the desktop app the UI is local and the server is elsewhere; on the web both share an origin. */
export const isDesktop = "__TAURI__" in window;

/** The hosted service. Another address is only for development. */
export const CLOUD: string = import.meta.env.VITE_CLOUD ?? "https://app.noteheim.com";
/** The website, where the scripts of others run: the check for robots and the payments. */
export const SITE: string = import.meta.env.VITE_SITE ?? "https://noteheim.com";

interface Server {
  url: string;
  token: string;
  media_key: string;
  /** It is the hosted service, which has plans. */
  cloud?: boolean;
}

/** Someone who types a bare address means https, except where a certificate is unlikely: on their own network. */
export function withScheme(address: string): string {
  const a = address.trim().replace(/\/+$/, "");
  if (/^https?:\/\//i.test(a)) return a;
  const local = /^(\[.*\]|\d+(\.\d+){3}|[^.:/]+|.*\.(local|lan|home|internal|localhost|home\.arpa))(:\d+)?$/i;
  return (local.test(a) ? "http://" : "https://") + a;
}

export let server: Server = JSON.parse(localStorage.getItem("server") ?? '{"url":"","token":"","media_key":""}');

export function setServer(s: Server) {
  server = s;
  localStorage.setItem("server", JSON.stringify(s));
}

/** What the cloud says about a refusal besides the text. */
export interface Refusal {
  error?: string;
  /** Fair use: what there was too much of, and when it goes on. */
  kind?: Kind;
  until?: number;
  /** The space is full, and the file needs this many bytes. */
  full?: boolean;
  need?: number;
  /** The file is too large for the plan. */
  big?: boolean;
  /** Too many devices. One of them has to be signed out first. */
  devices?: { id: number; device: string; last_seen: number }[];
  /** No device with the key has signed in since the password was reset. */
  locked?: boolean;
  /** Only after the check for robots, because there were too many wrong passwords. */
  human?: boolean;
}

export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
    public extra: Refusal = {},
  ) {
    super(message);
  }
}

export function headers(): Record<string, string> {
  return server.token ? { Authorization: `Bearer ${server.token}` } : {};
}

/** The cloud takes no more than 64 KB this way. */
const PLAIN = 60_000;
/**
 * The desktop app's page comes from another origin, so the webview first asks the server if it may send a request, for
 * every note again. In the cloud each of these questions counts, and only a plain POST needs none.
 */
function plain(method: string, path: string, body: unknown): [string, RequestInit] | null {
  if (!isDesktop || !server.cloud) return null;
  const text = JSON.stringify({ method, path, token: server.token || undefined, body });
  return new TextEncoder().encode(text).length > PLAIN ? null : ["/api/plain", { method: "POST", body: text }];
}

/** Throws ApiError when the server answers with an error, TypeError or DOMException when it can't be reached. */
export async function api<T = any>(method: string, path: string, body?: unknown): Promise<T> {
  const [to, request] = plain(method, path, body) ?? [path, {
    method,
    headers: { ...headers(), ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
    body: body === undefined ? undefined : JSON.stringify(body),
  }];
  const res = await fetch(server.url + to, {
    ...request,
    // After a laptop wakes up, requests on old connections hang. Give up and retry on a new one.
    signal: AbortSignal.timeout(15_000),
  });
  if (!res.ok) throw await toError(res);
  return res.status === 204 || res.status === 201 ? (undefined as T) : res.json();
}

export const toError = async (res: Response) => refusal(res.status, await res.text().catch(() => ""));

export function refusal(status: number, text: string) {
  let body: Refusal | null = null;
  try {
    body = JSON.parse(text);
  } catch {
    // Cloudflare's own page: the service has used up its day, which ends at midnight in UTC.
    if (server.cloud && status === 429 && text.includes("1027")) body = { kind: "service", until: Math.ceil(Date.now() / 86400_000) * 86400_000 };
  }
  return refused(status, body ?? {});
}
/** Also for a single one of the notes in a request. */
export function refused(status: number, body: Refusal) {
  if (body.kind && body.until) void import("./limits").then((m) => m.warn(body.kind!, 0, body.until!));
  // A proxy in front of a stopped server answers with its own error page. That is "unreachable", not a refusal.
  return new ApiError(status, body.error ?? `The server answered with error ${status}`, body);
}

/** Browsers have a cookie. The desktop app's key is in the address, because a header would need a question first, see plain(). */
const mediaKey = () => (server.media_key ? `?k=${server.media_key}` : "");
/** Addresses of encrypted files. The names are not in them, because the server doesn't know them. */
export const thumbUrl = (id: string) => `${server.url}/thumbs/${id}${mediaKey()}`;
export const fileUrl = (id: string) => `${server.url}/files/${id}${mediaKey()}`;

export function deviceName() {
  const ua = navigator.userAgent;
  const os =
    /iPhone|iPad/.exec(ua)?.[0] ?? /Android|Windows|Mac|Linux/.exec(ua)?.[0] ?? "Unknown device";
  if (isDesktop) return `${os} app`;
  // Edge and Opera say that they are Chrome too, and Chrome says that it's Safari.
  const [browser] = Object.entries({ Edge: /Edg/, Opera: /OPR|OPT/, Firefox: /Firefox|FxiOS/, Chrome: /Chrome|CriOS/, Safari: /Safari/ }).find(([, is]) => is.test(ua)) ?? ["browser"];
  return `${os}, ${browser}`;
}

/** UUIDv7. Not crypto.randomUUID, which doesn't exist on plain http:// addresses. */
export function uuid() {
  const b = crypto.getRandomValues(new Uint8Array(16));
  let t = Date.now();
  for (let i = 5; i >= 0; i--, t = Math.floor(t / 256)) b[i] = t % 256;
  b[6] = (b[6] & 0x0f) | 0x70;
  b[8] = (b[8] & 0x3f) | 0x80;
  const h = Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}
