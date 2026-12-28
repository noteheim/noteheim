declare module "omggif" {
  export class GifReader {
    constructor(bytes: Uint8Array);
    width: number;
    height: number;
    numFrames(): number;
    /** The delay is in hundredths of a second. */
    frameInfo(i: number): { x: number; y: number; width: number; height: number; delay: number; disposal: number };
    /** Transparent pixels stay as they were. */
    decodeAndBlitFrameRGBA(i: number, pixels: Uint8ClampedArray): void;
  }
}
