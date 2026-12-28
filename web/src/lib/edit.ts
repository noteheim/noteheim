/*
 * Changes to a photo before it's sent. The Android app has the same in Edit.kt.
 *
 * What is drawn on it is in pixels of the original picture, from its top left corner, so it turns with the picture. The
 * crop is in the same pixels, but as the turned picture is seen, from the middle of the picture.
 */

export interface Box {
  x: number;
  y: number;
  w: number;
  h: number;
}
export interface Line {
  color: string;
  size: number;
  points: number[];
}
export interface Label {
  color: string;
  /** The height of a line of text. */
  size: number;
  text: string;
  /** The middle of it. */
  x: number;
  y: number;
  /** In radians. It is upright for whoever writes it, also on a turned picture. */
  angle: number;
}
export interface Edits {
  /** Quarter turns to the right. */
  turns: number;
  /** In degrees, up to 45 to either side. */
  tilt: number;
  /** Null: all of it. */
  crop: Box | null;
  items: (Line | Label)[];
}
export interface Size {
  width: number;
  height: number;
}

export const NONE: Edits = { turns: 0, tilt: 0, crop: null, items: [] };
export const isLabel = (i: Line | Label): i is Label => "text" in i;

/** iPhones can't draw on anything larger than 4096 × 4096. */
const LARGEST = 4096;

export const angle = (e: Edits) => ((e.turns * 90 + e.tilt) * Math.PI) / 180;
const turn = (x: number, y: number, a: number) => [x * Math.cos(a) - y * Math.sin(a), x * Math.sin(a) + y * Math.cos(a)];

/** From the turned picture to the pixels of the original. */
export function toPicture(p: Size, e: Edits, x: number, y: number) {
  const [a, b] = turn(x, y, -angle(e));
  return [a + p.width / 2, b + p.height / 2];
}
export const fromPicture = (p: Size, e: Edits, x: number, y: number) => turn(x - p.width / 2, y - p.height / 2, angle(e));

const corners = ({ x, y, w, h }: Box) => [[x, y], [x + w, y], [x, y + h], [x + w, y + h]];

/** The part to keep. A tilted picture has empty corners, so it shrinks to the middle until there are none in it. */
export function cropped(p: Size, e: Edits): Box {
  const [w, h] = e.turns % 2 ? [p.height, p.width] : [p.width, p.height];
  const box = e.crop ?? { x: -w / 2, y: -h / 2, w, h };
  let s = 1;
  for (const [x, y] of corners(box)) {
    const [a, b] = turn(x, y, -angle(e));
    s = Math.min(s, p.width / 2 / Math.abs(a), p.height / 2 / Math.abs(b));
  }
  return { x: box.x * s, y: box.y * s, w: box.w * s, h: box.h * s };
}

/** As far from one crop to another as the picture reaches. */
function towards(p: Size, e: Edits, from: Box, to: Box): Box {
  let t = 1;
  const ends = corners(to);
  for (const [i, [x, y]] of corners(from).entries()) {
    const a = turn(x, y, -angle(e));
    const b = turn(ends[i][0], ends[i][1], -angle(e));
    for (const [k, half] of [p.width / 2, p.height / 2].entries())
      if (Math.abs(b[k]) > half && b[k] !== a[k]) t = Math.min(t, Math.max(0, (Math.sign(b[k]) * half - a[k]) / (b[k] - a[k])));
  }
  const at = (k: keyof Box) => from[k] + (to[k] - from[k]) * t;
  return { x: at("x"), y: at("y"), w: at("w"), h: at("h") };
}

/** Moves the edges of the crop: -1 is the left or the top one, 1 the other, and 0 with 0 all of it. It never gets smaller than `least`. */
export function dragged(p: Size, e: Edits, from: Box, [left, top]: [number, number], dx: number, dy: number, least: number): Box {
  const one = (at: number, size: number, edge: number, by: number, all: boolean) => {
    if (all) return [at + by, size];
    const room = Math.max(0, size - least);
    if (edge < 0) return [at + Math.min(by, room), size - Math.min(by, room)];
    return [at, edge > 0 ? size + Math.max(by, -room) : size];
  };
  const all = !left && !top;
  // One direction after the other, so it can slide along an edge of the picture.
  const [x, w] = one(from.x, from.w, left, dx, all);
  const sideways = towards(p, e, from, { ...from, x, w });
  const [y, h] = one(from.y, from.h, top, dy, all);
  return towards(p, e, sideways, { ...sideways, y, h });
}

/** A quarter to the right, and the crop stays on the same part of the picture. */
export const turned = (e: Edits): Edits => ({
  ...e,
  turns: (e.turns + 1) % 4,
  crop: e.crop && { x: -(e.crop.y + e.crop.h), y: e.crop.x, w: e.crop.h, h: e.crop.w },
});

const font = (l: Label) => `600 ${l.size / 1.2}px system-ui, -apple-system, "Segoe UI", Roboto, "Noto Sans", sans-serif`;
let ruler: CanvasRenderingContext2D | undefined;
/** Half of its width and height. */
export function reach(l: Label) {
  ruler ??= document.createElement("canvas").getContext("2d")!;
  ruler.font = font(l);
  const lines = l.text.split("\n");
  return [Math.max(l.size, ...lines.map((t) => ruler!.measureText(t).width)) / 2, (lines.length * l.size) / 2];
}

/** The text under a point, the topmost one. `extra`: a finger isn't exact. */
export function labelAt(items: Edits["items"], x: number, y: number, extra: number) {
  return items.findLastIndex((i) => {
    if (!isLabel(i)) return false;
    const [a, b] = turn(x - i.x, y - i.y, -i.angle);
    const [w, h] = reach(i);
    return Math.abs(a) <= w + extra && Math.abs(b) <= h + extra;
  });
}

/** Draws the turned picture around the point 0, 0. */
export function paint(ctx: CanvasRenderingContext2D, picture: CanvasImageSource, p: Size, e: Edits) {
  ctx.save();
  ctx.rotate(angle(e));
  ctx.translate(-p.width / 2, -p.height / 2);
  ctx.imageSmoothingQuality = "high";
  ctx.drawImage(picture, 0, 0, p.width, p.height);
  ctx.lineCap = ctx.lineJoin = "round";
  for (const i of e.items) {
    ctx.fillStyle = ctx.strokeStyle = i.color;
    if (isLabel(i)) {
      const lines = i.text.split("\n");
      ctx.save();
      ctx.translate(i.x, i.y);
      ctx.rotate(i.angle);
      ctx.font = font(i);
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      lines.forEach((t, n) => ctx.fillText(t, 0, (n - (lines.length - 1) / 2) * i.size));
      ctx.restore();
    } else {
      const [x, y, ...rest] = i.points;
      ctx.lineWidth = i.size;
      ctx.beginPath();
      ctx.moveTo(x, y);
      if (!rest.length) ctx.lineTo(x + 0.01, y); // a dot
      // Through the middle between two points, with the points pulling, so it has no corners.
      for (let n = 0; n < rest.length; n += 2) {
        const [a, b, c, d] = [rest[n], rest[n + 1], rest[n + 2] ?? rest[n], rest[n + 3] ?? rest[n + 1]];
        ctx.quadraticCurveTo(a, b, (a + c) / 2, (b + d) / 2);
      }
      ctx.stroke();
    }
  }
  ctx.restore();
}

/** The result. */
export function render(picture: CanvasImageSource, p: Size, e: Edits) {
  const box = cropped(p, e);
  const scale = Math.min(1, LARGEST / Math.max(box.w, box.h));
  const c = document.createElement("canvas");
  c.width = Math.max(1, Math.round(box.w * scale));
  c.height = Math.max(1, Math.round(box.h * scale));
  const ctx = c.getContext("2d")!;
  ctx.scale(c.width / box.w, c.height / box.h);
  ctx.translate(-box.x, -box.y);
  paint(ctx, picture, p, e);
  return c;
}
