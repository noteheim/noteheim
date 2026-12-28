import { cutter } from "./pieces";
import { BARS, encode, heights } from "./wave";

/** Decoding needs a hundred times the size of the file. In a longer sound only a second of every bar is heard. */
const WHOLE = 15 * 60;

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
