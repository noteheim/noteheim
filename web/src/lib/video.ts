import { BlobSource, BufferTarget, canEncodeAudio, canEncodeVideo, CanvasSink, Conversion, Input, MATROSKA, MP4, Mp4OutputFormat, MPEG_TS, Output, QTFF, WEBM } from "mediabunny";
import { shapes, SOUND, type Shape } from "./media";

/* Reading and compressing videos. Only downloaded when somebody adds one. */

/** One with less than this is copied, because it would only get worse. */
const SMALL_SOUND = 140e3;

const read = (file: Blob) => new Input({ source: new BlobSource(file), formats: [MP4, QTFF, WEBM, MATROSKA, MPEG_TS] });

/** Throws when this browser can't read it. */
export async function inspect(file: Blob) {
  using input = read(file);
  const track = await input.getPrimaryVideoTrack();
  if (!track || !(await track.canDecode())) throw new Error("can't decode");
  const [width, height, seconds] = await Promise.all([track.getDisplayWidth(), track.getDisplayHeight(), input.computeDuration()]);
  const sink = new CanvasSink(track, { width: Math.min(width, 1920), fit: "contain" });
  const picture = (await sink.getCanvas((await track.getFirstTimestamp()) + Math.min(0.1, seconds / 2)))?.canvas;
  if (!picture) throw new Error("no picture");
  const all = shapes(width, height, file.size, seconds);
  const possible = await Promise.all(all.map((s) => canEncodeVideo("avc", { width: s.width, height: s.height, bitrate: s.bitrate })));
  return { width, height, seconds, picture, silent: !(await input.getPrimaryAudioTrack()), shapes: all.filter((_, i) => possible[i]) };
}

/** Throws when it doesn't work or when it was stopped. */
export async function shrink(file: File, to: Shape, signal: AbortSignal, progress: (part: number) => void): Promise<File> {
  using input = read(file);
  const [track, sound] = await Promise.all([input.getPrimaryVideoTrack(), input.getPrimaryAudioTrack()]);
  const { averagePacketRate: rate } = await track!.computePacketStats(200);
  const output = new Output({ format: new Mp4OutputFormat({ fastStart: "in-memory" }), target: new BufferTarget() });
  const audio = async () => {
    const codec = await sound!.getCodec();
    if (codec === "aac" && (await sound!.computePacketStats(200)).averageBitrate <= SMALL_SOUND) return {};
    if (await canEncodeAudio("aac", { bitrate: SOUND })) return { codec: "aac" as const, bitrate: SOUND, numberOfChannels: Math.min(2, await sound!.getNumberOfChannels()), forceTranscode: true };
    return codec === "aac" || codec === "mp3" ? {} : { codec: "opus" as const, bitrate: SOUND };
  };
  const conversion = await Conversion.init({
    input,
    output,
    tracks: "primary",
    tags: {}, // a phone writes where it was
    showWarnings: false,
    video: {
      width: to.width,
      height: to.height,
      fit: "fill",
      codec: "avc",
      bitrate: to.bitrate,
      // Every second one of 60, and not two of three from 50. Without it WebKitGTK ignores the bitrate. A recording of a
      // screen can begin with a few and get more.
      frameRate: rate < 20 ? 30 : rate / Math.ceil(rate / 30.5),
      keyFrameInterval: 2,
      allowRotationMetadata: false,
      allowTransformationMetadata: false,
      forceTranscode: true,
    },
    audio: sound ? await audio() : undefined,
  });
  if (conversion.utilizedTracks.length < (sound ? 2 : 1)) throw new Error("a track can't be converted");
  conversion.onProgress = progress;
  const stop = () => void conversion.cancel();
  signal.addEventListener("abort", stop);
  try {
    signal.throwIfAborted();
    await conversion.execute();
  } finally {
    signal.removeEventListener("abort", stop);
  }
  signal.throwIfAborted();
  return new File([output.target.buffer!], file.name.replace(/(\.[^.]*)?$/, ".mp4"), { type: "video/mp4" });
}
