import { api, ApiError, headers, refusal, server } from "./api";
import { FRAME, SEALED_FRAME, sealedSize, sealPart, sealThumb } from "./crypto";
import type { Upload } from "./db";
import type { FileInfo } from "./types";

const MIN_CHUNK = 256 * 1024;
const STALLED = 30_000;
let chunkSize = 8 * 1024 * 1024;

/** So much of the encrypted file goes in one request. */
const piece = () => Math.floor(chunkSize / SEALED_FRAME) * SEALED_FRAME;

/** Uploads what the server doesn't have yet. Calling it again after any failure resumes. A file that fits into one request needs only that. */
export async function sendFile(f: FileInfo, { file, thumb }: Upload, signal: AbortSignal, progress: (part: number) => void) {
  const size = sealedSize(file.size);
  let received = 0;
  if (!size || size > piece()) ({ received } = await api<{ received: number }>("POST", "/api/files", { id: f.id, size }));
  while (received < size) {
    signal.throwIfAborted();
    const frame = Math.floor(received / SEALED_FRAME);
    const start = frame * SEALED_FRAME;
    try {
      const part = await sealPart(f.key, file, frame * FRAME, (piece() / SEALED_FRAME) * FRAME);
      received = await patch(`${f.id}?offset=${start}${start ? "" : `&size=${size}`}`, part, signal, (sent) => progress((start + sent) / size));
    } catch (e) {
      // A proxy in front of the server allows only smaller requests.
      if (e instanceof ApiError && e.status === 413 && chunkSize > MIN_CHUNK) chunkSize /= 2;
      else throw e;
    }
  }
  if (thumb) {
    const res = await fetch(`${server.url}/api/files/${f.id}/thumb`, { method: "PUT", headers: headers(), body: await sealThumb(f.key, thumb), signal });
    // Without it the picture is only slower. A proxy that allows only smaller requests would refuse it forever.
    if (!res.ok && res.status !== 413) throw refusal(res.status, await res.text());
  }
}

/** XMLHttpRequest, because fetch can't report upload progress. */
function patch(where: string, chunk: Blob, signal: AbortSignal, progress: (sent: number) => void) {
  return new Promise<number>((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    const abort = () => xhr.abort();
    let timer = 0;
    const alive = () => {
      clearTimeout(timer);
      timer = window.setTimeout(abort, STALLED);
    };
    xhr.open("PATCH", `${server.url}/api/files/${where}`);
    for (const [k, v] of Object.entries(headers())) xhr.setRequestHeader(k, v);
    xhr.upload.onprogress = (e) => (alive(), progress(e.loaded));
    xhr.onload = () => {
      let received: number | undefined;
      try {
        received = JSON.parse(xhr.responseText).received;
      } catch {} // an error page from a proxy
      if (xhr.status === 200 && received !== undefined) resolve(received);
      else reject(refusal(xhr.status, xhr.responseText));
    };
    xhr.onerror = xhr.onabort = () => reject(new TypeError("Connection lost"));
    xhr.onloadend = () => (clearTimeout(timer), signal.removeEventListener("abort", abort));
    signal.addEventListener("abort", abort);
    alive();
    xhr.send(chunk);
  });
}
