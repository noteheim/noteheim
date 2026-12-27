import { isDesktop } from "./api";
import { prepare } from "./media";

/** AAC plays everywhere, also on older iPhones. The others are for browsers that can't write it, like Firefox. */
const TYPES = ["audio/mp4;codecs=mp4a.40.2", "audio/webm;codecs=opus", "audio/ogg;codecs=opus"];
// WebKitGTK, which is in the Linux app, writes MP4 files that break after a second.
if (/Linux.*AppleWebKit\/605/.test(navigator.userAgent)) TYPES.shift();
const EXTENSIONS: Record<string, string> = { "audio/mp4": "m4a", "audio/webm": "webm", "audio/ogg": "ogg" };
const TICK = 50;
const BARS = 48;

const two = (n: number) => String(n).padStart(2, "0");
function name(type: string) {
  const d = new Date();
  const day = `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())}`;
  return `Voice memo ${day} ${two(d.getHours())}.${two(d.getMinutes())}.${EXTENSIONS[type] ?? "audio"}`;
}

/** So many bars that they fit into the note, each as loud as the loudest moment in it. */
export function shrink(levels: number[]) {
  const loudest = (some: number[]) => some.reduce((a, b) => Math.max(a, b), 0);
  const top = Math.max(loudest(levels), 0.1);
  return Array.from({ length: BARS }, (_, i) => {
    const from = Math.floor((i * levels.length) / BARS);
    return loudest(levels.slice(from, Math.max(from + 1, Math.floor(((i + 1) * levels.length) / BARS)))) / top;
  });
}
const pack = (levels: number[]) => btoa(String.fromCharCode(...shrink(levels).map((l) => Math.round(l * 255))));
/** Files that aren't memos, and memos edited in an app from before them, have a flat line. */
export function unpack(waveform?: string) {
  try {
    const levels = Array.from(atob(waveform ?? ""), (c) => c.charCodeAt(0) / 255);
    if (levels.length) return levels.slice(0, BARS);
  } catch { /* not from us */ }
  return Array<number>(BARS).fill(0);
}
/** One stroke for each level, in a box that is 4 wide for each of them and 28 high. */
export const bars = (levels: number[]) => levels.map((l, i) => `M${i * 4 + 2} ${(14 - Math.max(1, l * 12)).toFixed(1)}V${(14 + Math.max(1, l * 12)).toFixed(1)}`).join("");

/** What to tell somebody whose microphone couldn't be used. */
export function explain(e: unknown) {
  if (!navigator.mediaDevices) return "Browsers allow the microphone only on https:// addresses. Open Noteheim with HTTPS or use one of the apps.";
  if (typeof MediaRecorder === "undefined") return `${isDesktop ? "The version of WebKitGTK on this computer" : "This browser"} can't record sound.`;
  const { name } = e as Error;
  if (name === "NotFoundError") return "There is no microphone.";
  if (name !== "NotAllowedError") return "The microphone couldn't be used. Another app may be using it.";
  return `Noteheim isn't allowed to use the microphone. You can change it in the ${isDesktop ? "privacy settings of this computer" : "browser's settings for this page"}.`;
}

export class Recording {
  seconds = $state(0);
  levels = $state.raw<number[]>([]);
  paused = $state(false);

  private chunks: Blob[] = [];
  private recorder: MediaRecorder;
  private timer = 0;
  private last = performance.now();
  private audio?: AudioContext;
  private lock?: WakeLockSentinel;

  /** `interrupted` is called when it can't go on, for example because of a phone call. What was recorded is still there. */
  static async start(interrupted: () => void) {
    for (const el of document.querySelectorAll<HTMLMediaElement>("audio, video")) el.pause();
    if (typeof MediaRecorder === "undefined") throw new Error();
    const stream = await navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1, echoCancellation: false } });
    try {
      return new Recording(stream, interrupted);
    } catch (e) {
      stream.getTracks().forEach((t) => t.stop());
      throw e;
    }
  }

  private constructor(private stream: MediaStream, interrupted: () => void) {
    const mimeType = TYPES.find((t) => MediaRecorder.isTypeSupported(t));
    this.recorder = new MediaRecorder(stream, { mimeType, audioBitsPerSecond: 64_000 });
    this.recorder.ondataavailable = (e) => this.chunks.push(e.data);
    // Not in pieces: Chromium can only write a file that can be skipped through when it gets no interval.
    this.recorder.start();
    const [track] = stream.getAudioTracks();
    track.onended = track.onmute = () => this.recorder.state !== "inactive" && interrupted();

    const wave = new Uint8Array(1024);
    let analyser: AnalyserNode | undefined;
    try {
      this.audio = new AudioContext();
      analyser = this.audio.createAnalyser();
      analyser.fftSize = wave.length;
      this.audio.createMediaStreamSource(stream).connect(analyser);
      void this.audio.resume();
    } catch { /* it records without showing how loud it is */ }
    this.timer = window.setInterval(() => {
      const now = performance.now();
      if (!this.paused) {
        this.seconds += (now - this.last) / 1000;
        analyser?.getByteTimeDomainData(wave);
        const loud = Math.sqrt(wave.reduce((sum, x) => sum + (analyser ? (x - 128) ** 2 : 0), 0) / wave.length) / 128;
        // In decibels, because that is how ears work. Under -50 it's silence.
        this.levels = [...this.levels, Math.min(1, Math.max(0, 1 + (20 * Math.log10(loud || 1e-9)) / 50))];
      }
      this.last = now;
    }, TICK);
    navigator.wakeLock?.request("screen").then((l) => (this.recorder.state === "inactive" ? void l.release() : (this.lock = l)), () => {});
  }

  pause(on: boolean) {
    if (on === this.paused) return;
    this.recorder[on ? "pause" : "resume"]();
    this.paused = on;
  }

  private close() {
    clearInterval(this.timer);
    this.stream.getTracks().forEach((t) => ((t.onended = t.onmute = null), t.stop()));
    void this.audio?.close();
    void this.lock?.release();
  }

  cancel() {
    this.recorder.onstop = null;
    if (this.recorder.state !== "inactive") this.recorder.stop();
    this.close();
  }

  /** The finished memo, ready for sending. */
  async stop() {
    if (this.recorder.state !== "inactive") {
      const done = new Promise((r) => (this.recorder.onstop = r));
      this.recorder.stop();
      await done;
    }
    this.close();
    // What was asked for isn't always what it wrote.
    const type = (this.chunks[0]?.type || this.recorder.mimeType || "audio/mp4").split(";")[0].replace("video/", "audio/");
    const p = await prepare(new File(this.chunks, name(type), { type }));
    p.info.duration = this.seconds; // some browsers write a wrong one into the file
    p.info.waveform = pack(this.levels);
    return p;
  }
}
