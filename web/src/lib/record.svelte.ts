import { isDesktop } from "./api";
import { Level, LOUD } from "./level";
import { pack } from "./wave";

/** Opus needs half the size of AAC for the same speech. Chromium and Safari only write it into WebM. AAC is for Safari before 18.4. */
const TYPES = ["audio/webm;codecs=opus", "audio/ogg;codecs=opus", "audio/mp4;codecs=mp4a.40.2"];
// WebKitGTK, which is in the Linux app, writes MP4 files that break after a second.
if (/Linux.*AppleWebKit\/605/.test(navigator.userAgent)) TYPES.pop();
const EXTENSIONS: Record<string, string> = { "audio/mp4": "m4a", "audio/webm": "webm", "audio/ogg": "ogg" };
const TICK = 50;
/** The recorder hears everything this much later, so that a word is already as loud as it should be when it starts. */
const AHEAD = 300;
/** What the limiter lets through is bent under 0.85, so that it's never cut off. */
const CEILING = Float32Array.from({ length: 2049 }, (_, i) => {
  const x = i / 1024 - 1;
  return Math.abs(x) < 0.7 ? x : Math.sign(x) * (0.7 + 0.15 * Math.tanh((Math.abs(x) - 0.7) / 0.15));
});
const wait = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

const two = (n: number) => String(n).padStart(2, "0");
function name(type: string) {
  const d = new Date();
  const day = `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())}`;
  return `Voice memo ${day} ${two(d.getHours())}.${two(d.getMinutes())}.${EXTENSIONS[type] ?? "audio"}`;
}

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
  /** The power of every moment, and of the loudest one. */
  levels = $state.raw<number[]>([]);
  top = 0;
  paused = $state(false);

  private chunks: Blob[] = [];
  private recorder: MediaRecorder;
  private timer = 0;
  private last = performance.now();
  /** How much later the recorder hears it. */
  private late = 0;
  private starting = 0;
  private lock?: WakeLockSentinel;

  /** `interrupted` is called when it can't go on, for example because of a phone call. What was recorded is still there. */
  static async start(interrupted: () => void) {
    for (const el of document.querySelectorAll<HTMLMediaElement>("audio, video")) el.pause();
    if (typeof MediaRecorder === "undefined") throw new Error();
    // Now, so that nothing can be missing when the memo is finished.
    await import("./prepare");
    const stream = await navigator.mediaDevices.getUserMedia({ audio: {
      // Without echo cancellation, Chromium also leaves out the others that aren't asked for. Its gain control would change the microphone for other apps too.
      channelCount: 1, echoCancellation: false, noiseSuppression: true, autoGainControl: false,
    } });
    let audio: AudioContext | undefined;
    try {
      audio = new AudioContext({ latencyHint: "balanced" });
      await Promise.race([audio.resume(), wait(500)]); // it never answers when the browser doesn't allow it
    } catch { /* it records without showing how loud it is */ }
    try {
      return new Recording(stream, interrupted, audio);
    } catch (e) {
      void audio?.close();
      stream.getTracks().forEach((t) => t.stop());
      throw e;
    }
  }

  private constructor(private stream: MediaStream, interrupted: () => void, private audio?: AudioContext) {
    const wave = new Float32Array(2048);
    let analyser: AnalyserNode | undefined;
    let gain: GainNode | undefined;
    let sound = stream;
    if (audio) try {
      // Under a voice there is only rumble and the hand on the phone.
      const voice = new BiquadFilterNode(audio, { type: "highpass", frequency: 80 });
      analyser = new AnalyserNode(audio, { fftSize: wave.length });
      audio.createMediaStreamSource(stream).connect(voice).connect(analyser);
      // What isn't running would record silence.
      if (audio.state === "running") {
        const out = new MediaStreamAudioDestinationNode(audio, { channelCount: 1 });
        const ahead = new DelayNode(audio, { delayTime: AHEAD / 1000 });
        const loudest = new DynamicsCompressorNode(audio, { threshold: -6, knee: 0, ratio: 20, attack: 0.001, release: 0.1 });
        const louder = new GainNode(audio);
        voice.connect(ahead).connect(louder).connect(loudest).connect(new WaveShaperNode(audio, { curve: CEILING })).connect(out);
        audio.onstatechange = () => audio.state !== "running" && interrupted();
        [sound, gain, this.late] = [out.stream, louder, AHEAD];
      }
    } catch { /* then as the microphone gives it */ }

    const mimeType = TYPES.find((t) => MediaRecorder.isTypeSupported(t));
    this.recorder = new MediaRecorder(sound, { mimeType, audioBitsPerSecond: mimeType?.includes("opus") ? 32_000 : 64_000 });
    this.recorder.ondataavailable = (e) => this.chunks.push(e.data);
    // Not in pieces: Chromium can only write a file that can be skipped through when it gets no interval.
    if (!this.late) this.recorder.start();
    else this.starting = window.setTimeout(() => {
      try {
        this.recorder.start();
      } catch {
        interrupted();
      }
    }, this.late);
    const [track] = stream.getAudioTracks();
    track.onended = track.onmute = () => this.recorder.state !== "inactive" && interrupted();

    const level = new Level();
    this.timer = window.setInterval(() => {
      const now = performance.now();
      if (!this.paused) {
        this.seconds += (now - this.last) / 1000;
        analyser?.getFloatTimeDomainData(wave);
        let power = wave.reduce((sum, x) => sum + x * x, 0) / wave.length;
        if (gain) {
          const more = level.next(power);
          // The compressor makes everything one and a half times louder by itself.
          gain.gain.setTargetAtTime(more / 1.5, audio!.currentTime, 0.03);
          // As it will be in the file. So a knock isn't the only thing in the waveform.
          power = Math.min(LOUD, power * more ** 2);
        }
        this.top = Math.max(this.top, power);
        this.levels = [...this.levels, power];
      }
      this.last = now;
    }, TICK);
    navigator.wakeLock?.request("screen").then((l) => (this.recorder.state === "inactive" ? void l.release() : (this.lock = l)), () => {});
  }

  /** Now, from 0 to 1. In decibels, because that is how ears work. */
  get loud() {
    return Math.min(1, Math.max(0, 1 + Math.log10(this.levels.at(-1) || 1e-9) / 5));
  }

  pause(on: boolean) {
    if (on === this.paused) return;
    this.paused = on;
    setTimeout(() => this.recorder.state !== "inactive" && this.recorder[on ? "pause" : "resume"](), this.late);
  }

  private close() {
    clearInterval(this.timer);
    clearTimeout(this.starting);
    this.stream.getTracks().forEach((t) => ((t.onended = t.onmute = null), t.stop()));
    if (this.audio) (this.audio.onstatechange = null), void this.audio.close();
    void this.lock?.release();
  }

  cancel() {
    this.recorder.onstop = null;
    if (this.recorder.state !== "inactive") this.recorder.stop();
    this.close();
  }

  /** The finished memo, ready for sending. */
  async stop() {
    clearInterval(this.timer);
    await wait(this.late); // for the last word
    if (this.recorder.state !== "inactive") {
      const done = new Promise((r) => (this.recorder.onstop = r));
      this.recorder.stop();
      await done;
    }
    this.close();
    // What was asked for isn't always what it wrote.
    const type = (this.chunks[0]?.type || this.recorder.mimeType || "audio/mp4").split(";")[0].replace("video/", "audio/");
    // A browser that doesn't let us listen while it records says that all of it was silent. Then the file is measured.
    const waveform = this.levels.some((l) => l) ? pack(this.levels) : undefined;
    const { prepare } = await import("./prepare");
    const p = await prepare(new File(this.chunks, name(type), { type }), waveform);
    p.info.duration = this.seconds; // some browsers write a wrong one into the file
    return p;
  }
}
