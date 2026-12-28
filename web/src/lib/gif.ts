import { GifReader } from "omggif";
import { BufferTarget, canEncodeVideo, CanvasSource, Mp4OutputFormat, Output, QUALITY_HIGH } from "mediabunny";

/**
 * Only downloaded when somebody adds a GIF.
 *
 * The same as an MP4, which is several times smaller. "still" when nothing moves in it, and null when it has to stay a GIF:
 * it's transparent, it wouldn't get smaller, or this browser can't write H.264.
 */
export async function toVideo(file: File): Promise<File | "still" | null> {
  const gif = new GifReader(new Uint8Array(await file.arrayBuffer()));
  const count = gif.numFrames();
  if (count < 2) return "still";
  // H.264 needs even sizes, so an odd one loses a line of pixels.
  const [width, height] = [gif.width & ~1, gif.height & ~1];
  if (!width || !height || !(await canEncodeVideo("avc", { width, height, quality: QUALITY_HIGH }))) return null;

  const c = Object.assign(document.createElement("canvas"), { width, height });
  const ctx = c.getContext("2d", { alpha: false })!;
  const output = new Output({ format: new Mp4OutputFormat({ fastStart: "in-memory" }), target: new BufferTarget() });
  const source = new CanvasSource(c, { codec: "avc", quality: QUALITY_HIGH });
  output.addVideoTrack(source);
  await output.start();

  const picture = new ImageData(gif.width, gif.height);
  const { data } = picture;
  let at = 0;
  for (let i = 0; i < count; i++) {
    const frame = gif.frameInfo(i);
    const before = frame.disposal === 3 ? data.slice() : null;
    gif.decodeAndBlitFrameRGBA(i, data);
    for (let p = 3; p < data.length; p += 4) if (data[p] < 255) return output.cancel().then(() => null);
    ctx.putImageData(picture, 0, 0);
    // Browsers show frames without a time, or with an impossibly short one, for a tenth of a second.
    const seconds = frame.delay < 2 ? 0.1 : frame.delay / 100;
    await source.add(at, seconds);
    at += seconds;
    if (before) data.set(before);
    else if (frame.disposal === 2)
      for (let y = frame.y; y < frame.y + frame.height; y++) data.fill(0, 4 * (y * gif.width + frame.x), 4 * (y * gif.width + frame.x + frame.width));
  }
  await output.finalize();
  const { buffer } = output.target;
  return buffer && buffer.byteLength < file.size ? new File([buffer], file.name.replace(/(\.gif)?$/i, ".mp4"), { type: "video/mp4" }) : null;
}
