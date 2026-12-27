import { cutter } from "./pieces";
import type { FileInfo } from "./types";

/* How loud a sound is from start to end. The same as in Wave.kt of the Android app. */
const BARS = 48;
/** Decoding needs a hundred times the size of the file. In a longer sound only a second of every bar is heard. */
const WHOLE = 15 * 60;

/** Recorded here, and shown without the name and size of a file. */
export const isMemo = (f: FileInfo) => /^Voice memo \d{4}-/.test(f.name) && isAudio(f);
export const isAudio = (f: FileInfo) => f.mime.startsWith("audio/");

const loudest = (powers: number[]) => powers.reduce((a, b) => Math.max(a, b), 0);
/** So many bars that they fit into the note, each as loud as the loudest moment in it. */
const shrink = (powers: number[]) => Array.from({ length: BARS }, (_, i) => {
  const from = Math.floor((i * powers.length) / BARS);
  return loudest(powers.slice(from, Math.max(from + 1, Math.floor(((i + 1) * powers.length) / BARS))));
});
const encode = (bars: number[]) => btoa(String.fromCharCode(...bars.map((l) => Math.round(l * 255))));
/** From the power of every moment. */
export const pack = (powers: number[]) => encode(heights(shrink(powers)));
/** Music is about as loud all the time and would look like a brick. This makes its differences bigger, until the usual bar has 70% of the height. */
export function vary(levels: number[]) {
  const usual = [...levels].sort((a, b) => a - b)[levels.length >> 1];
  const bend = Math.min(12, Math.max(1, Math.log(0.7) / Math.log(Math.min(usual, 0.999))));
  return levels.map((l) => l ** bend);
}
/** A sound that nobody could measure has a flat line. */
export function unpack(waveform?: string) {
  try {
    const levels = Array.from(atob(waveform ?? ""), (c) => c.charCodeAt(0) / 255);
    if (levels.length) return vary(levels.slice(0, BARS));
  } catch { /* not from us */ }
  return Array<number>(BARS).fill(0);
}
/** One stroke for each level, in a box that is 4 wide for each of them and 28 high. */
export const bars = (levels: number[]) => levels.map((l, i) => `M${i * 4 + 2} ${(14 - Math.max(1, l * 12)).toFixed(1)}V${(14 + Math.max(1, l * 12)).toFixed(1)}`).join("");

/** The loudest has the whole height, also when all of it is quiet. The height is 30 decibels, because music is never much quieter than its loudest part. */
export function heights(powers: number[], top = loudest(powers)) {
  if (top < 1e-9) return powers.map(() => 0); // less than one step of 16 bits, there is nothing to hear
  return powers.map((p) => Math.max(0, 1 + (10 * Math.log10(p / top || 1e-9)) / 30));
}

function power(audio: AudioBuffer, from = 0, to = audio.length) {
  let sum = 0;
  for (let c = 0; c < audio.numberOfChannels; c++) for (const x of audio.getChannelData(c).subarray(from, Math.max(to, from + 1))) sum += x * x;
  return sum / Math.max(1, to - from) / audio.numberOfChannels;
}

/** Fails if this browser can't decode it. */
const decode = async (part: Blob) => new OfflineAudioContext(1, 1, 16000).decodeAudioData(await part.arrayBuffer());

/** Without decoding it. Infinity if nobody knows. */
function length(file: Blob) {
  const url = URL.createObjectURL(file);
  const el = new Audio();
  return new Promise<number>((resolve, reject) => {
    // A recording often doesn't say how long it is. The browser finds out when it has to go to the end.
    el.onloadedmetadata = () => (el.duration === Infinity ? ((el.currentTime = 1e9), setTimeout(resolve, 5000, Infinity)) : resolve(el.duration));
    el.ondurationchange = () => Number.isFinite(el.duration) && resolve(el.duration);
    el.onerror = () => reject(new Error("can't decode"));
    setTimeout(() => reject(new Error("timeout")), 8000);
    el.preload = "metadata";
    el.src = url;
    el.load(); // iOS doesn't start without it
  }).finally(() => URL.revokeObjectURL(url));
}

/** Nothing if this browser can't play it. */
export async function measure(file: Blob): Promise<{ waveform?: string; duration?: number }> {
  try {
    const place = (i: number, all: number) => Math.floor((i * all) / BARS);
    const duration = await length(file);
    // WebKit takes the length of the first part of a recording for all of it. Not even a studio has two megabytes a second.
    const known = Number.isFinite(duration) && file.size / duration < 2e6;
    if (known ? duration <= WHOLE : file.size < 5e6) {
      const audio = await decode(file);
      return { waveform: encode(heights(Array.from({ length: BARS }, (_, i) => power(audio, place(i, audio.length), place(i + 1, audio.length))))), duration: audio.duration };
    }
    const cut = await cutter(file);
    const some = 1e5 / file.size;
    const second = 1 / (known ? duration : (await decode(await cut(0.5, some))).duration / some);
    const powers: number[] = [];
    for (let i = 0; i < BARS; i++) powers.push(await Promise.resolve(cut(i / BARS, second)).then(decode).then(power, () => 0));
    return { waveform: powers.some((p) => p) ? encode(heights(powers)) : undefined, ...(known && { duration }) };
  } catch {
    return {};
  }
}
