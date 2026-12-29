/* A worker that makes a photo as small as the screen. The page would stand still while a big one is decoded and drawn. */

export interface Shrink { photo: Blob; width: number; height: number }

const page = self as unknown as { onmessage: (e: MessageEvent<Shrink>) => void; postMessage(small: Blob | null): void };

/** Null when it already fits, or when it can't be made smaller here. */
async function shrink({ photo, width, height }: Shrink) {
  const img = await createImageBitmap(photo);
  const scale = Math.min(width / img.width, height / img.height);
  if (scale >= 1) return null;
  const c = new OffscreenCanvas(Math.round(img.width * scale), Math.round(img.height * scale));
  const ctx = c.getContext("2d")!;
  ctx.imageSmoothingQuality = "high";
  ctx.drawImage(img, 0, 0, c.width, c.height);
  return c.convertToBlob({ type: "image/jpeg", quality: 0.95 });
}
page.onmessage = async (e) => page.postMessage(await shrink(e.data).catch(() => null));
