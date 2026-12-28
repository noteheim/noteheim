import type { Prepared } from "./media";
import type { FileInfo } from "./types";
import { isMemo } from "./wave";

/** What the start of the app needs of the transcripts. The rest is in transcribe.ts, and only loaded when there is something to do. */

export interface Job {
  /** The note that gets the text. */
  id: string;
  file: FileInfo;
  /** Somebody waits for it. */
  asked: boolean;
  tries: number;
}
const read = <T>(key: string): T[] => JSON.parse(localStorage.getItem(key) ?? "[]");

class Speech {
  /** Transcripts are on when there are any. */
  langs = $state.raw(read<string>("speech"));
  /** How much of a download is done. */
  part = $state<number | null>(null);
  /** How much of a memo is done, by note. */
  working = $state<Record<string, number>>({});
}
export const speech = new Speech();

// Written down, because the text may not be ready when somebody closes the app.
export const jobs = () => read<Job>("transcribe");
export const keep = (list: Job[]) => localStorage.setItem("transcribe", JSON.stringify(list));
export const drop = (id: string) => {
  keep(jobs().filter((j) => j.id !== id));
  delete speech.working[id];
};

/** Also when the app opens. */
export const transcribeAll = async () => void (speech.langs.length && jobs().length && (await import("./transcribe")).run());

export function startTranscript(id: string, file: FileInfo, asked = true) {
  keep([...jobs().filter((j) => j.id !== id), { id, file, asked, tries: 0 }]);
  speech.working[id] = 0;
  void transcribeAll();
}

export async function stopTranscript(id: string) {
  drop(id);
  (await import("./transcribe")).stop(id);
}

/** A memo that was just recorded here. */
export function wrote(id: string | undefined, sent: Prepared[]) {
  const memo = sent.find((p) => isMemo(p.info));
  if (id && memo && speech.langs.length) startTranscript(id, memo.info, false);
}
