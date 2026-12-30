import { uuid } from "./api";
import type { Shape } from "./media";
import { hold, invoke, mediaUrl, release } from "./platform";

/** The Linux app compresses videos itself, also those that the web view can't read, see desktop/src/linux/media.rs. */
export async function convert(file: File, { width, height, bitrate }: Shape, silent: boolean, signal: AbortSignal, progress: (part: number) => void): Promise<File> {
  const [id, to] = [uuid(), uuid()];
  const stop = () => release(id); // it looks whether this one is still there
  signal.addEventListener("abort", stop);
  const quiet: () => void = await (window as any).__TAURI__.event.listen("converting", (e: { payload: { id: string; part: number } }) => e.payload.id === id && progress(e.payload.part));
  try {
    await hold(file, id);
    signal.throwIfAborted();
    const size: number = await invoke("convert", { id, to, width, height, bitrate, silent });
    const res = await fetch(await mediaUrl({ url: `held:${to}`, key: "", size, mime: "video/mp4", name: "" }));
    if (!res.ok) throw new Error("The result can't be read");
    return new File([await res.blob()], file.name.replace(/(\.[^.]*)?$/, ".mp4"), { type: "video/mp4" });
  } finally {
    quiet();
    signal.removeEventListener("abort", stop);
    release(id);
    release(to);
  }
}
