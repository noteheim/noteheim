/**
 * Draws a map from the shapes that OpenFreeMap gives out, in our own colors. It's a picture that stays still,
 * so it needs no map library. The same as in Tiles.kt of the Android app.
 */

/** Another provider with the same layers (OpenMapTiles) only needs another address here. The credit under the map belongs to it. */
export const tileUrl = (z: number, x: number, y: number) => `https://tiles.openfreemap.org/planet/latest/${z}/${x}/${y}.pbf`;

/** A tile covers this many pixels. That's twice as much as usual, and it still has every street in a third of the download. */
export const TILE = 1024;

/** Where a place is on the map of the whole world (Web Mercator), from 0 to 1. It ends at 85 degrees. */
export const project = (lat: number, lon: number) => [(lon + 180) / 360, (1 - Math.asinh(Math.tan((Math.max(-85, Math.min(85, lat)) * Math.PI) / 180)) / Math.PI) / 2];

/** The place that many pixels to the right and down. */
export function shift(p: { lat: number; lon: number }, right: number, down: number, zoom: number) {
  const [x, y] = project(p.lat, p.lon);
  const size = TILE * 2 ** zoom;
  const lat = (Math.atan(Math.sinh(Math.PI * (1 - 2 * (y + down / size)))) * 180) / Math.PI;
  return { lat: Math.max(-85, Math.min(85, lat)), lon: ((((x + right / size) % 1) + 1) % 1) * 360 - 180, acc: null };
}

type Shape = { tags: Record<string, unknown>; type: number; lines: number[][] };
export type Layers = Record<string, Shape[]>;
/** Where a tile starts from the top left corner of the picture. */
export type Tile = { layers: Layers; left: number; top: number };

const WANTED = new Set(["landcover", "landuse", "water", "waterway", "building", "transportation", "transportation_name", "place"]);

/** The fields of a Protocol Buffers message: [number, value], where a value is a number or bytes. */
function* fields(b: Uint8Array): Generator<[number, number, Uint8Array]> {
  let i = 0;
  const varint = () => {
    let n = 0;
    for (let shift = 1; ; shift *= 128) {
      if (i >= b.length) throw new Error("The tile is cut off");
      n += (b[i] & 127) * shift;
      if (b[i++] < 128) return n;
    }
  };
  while (i < b.length) {
    const key = varint();
    const type = key & 7;
    if (type === 0) yield [key >> 3, varint(), b];
    else {
      const length = type === 2 ? varint() : type === 5 ? 4 : 8;
      yield [key >> 3, length, b.subarray(i, i + length)];
      i += length;
    }
  }
}
function numbers(b: Uint8Array) {
  const list: number[] = [];
  let n = 0;
  let shift = 1;
  for (const byte of b) {
    n += (byte & 127) * shift;
    shift *= 128;
    if (byte < 128) (list.push(n), (n = 0), (shift = 1));
  }
  return list;
}
const text = new TextDecoder();

/** https://github.com/mapbox/vector-tile-spec/tree/master/2.1 */
export function read(tile: Uint8Array): Layers {
  const layers: Layers = {};
  for (const [field, , layer] of fields(tile)) {
    if (field !== 3) continue;
    let name = "";
    let extent = 4096;
    const keys: string[] = [];
    const values: unknown[] = [];
    const features: Uint8Array[] = [];
    for (const [f, n, b] of fields(layer)) {
      if (f === 1) name = text.decode(b);
      else if (f === 2) features.push(b);
      else if (f === 3) keys.push(text.decode(b));
      else if (f === 4) for (const [kind, m, v] of fields(b)) values.push(kind === 1 ? text.decode(v) : m); // only text and whole numbers matter here
      else if (f === 5) extent = n;
    }
    if (!WANTED.has(name)) continue;
    layers[name] = features.map((feature) => {
      const shape: Shape = { tags: {}, type: 0, lines: [] };
      for (const [f, n, b] of fields(feature)) {
        if (f === 2) numbers(b).forEach((k, i, all) => i % 2 || (shape.tags[keys[k]] = values[all[i + 1]]));
        else if (f === 3) shape.type = n;
        else if (f === 4) shape.lines = lines(numbers(b), TILE / extent);
      }
      return shape;
    });
  }
  return layers;
}

/** Points after each other: x, y, x, y… A ring ends where it has started. */
function lines(commands: number[], scale: number) {
  const all: number[][] = [];
  let x = 0;
  let y = 0;
  const signed = (n: number) => (n % 2 ? -(n + 1) / 2 : n / 2);
  for (let i = 0; i < commands.length; ) {
    const command = commands[i] & 7;
    const count = commands[i++] >> 3;
    if (command === 7) {
      const ring = all.at(-1)!;
      ring.push(ring[0], ring[1]);
      continue;
    }
    for (let k = 0; k < count && i < commands.length; k++) {
      x += signed(commands[i++]);
      y += signed(commands[i++]);
      if (command === 1) all.push([]);
      all.at(-1)!.push(x * scale, y * scale);
    }
  }
  return all;
}

export const LIGHT = { land: "#efebe2", green: "#d3e5bf", water: "#a9d0e2", house: "#e5dfd3", edge: "#d8d0c0", road: "#ffffff", main: "#fbe5a6", mainEdge: "#dcc27f", rail: "#b3aca0", text: "#5b5648", strong: "#3a3730", wet: "#4d7f96" };
export const DARK: typeof LIGHT = { land: "#23292c", green: "#263a2d", water: "#1b4257", house: "#2d3437", edge: "#1b2023", road: "#444d51", main: "#6f5b2b", mainEdge: "#1b2023", rail: "#59615f", text: "#a9b0ae", strong: "#dfe3e1", wet: "#7fb0c6" };

/** How wide a road is where one street can be told from another, and its place in the order. */
const ROADS: [name: string, width: number][] = [["path", 1], ["track", 1.5], ["service", 2.5], ["minor", 5], ["tertiary", 6.5], ["secondary", 8], ["primary", 9], ["trunk", 9], ["motorway", 10]];
const GREEN = /^(grass|wood|cemetery|pitch|playground|park|garden)$/;

/** `part`: 1 where a street can be told from another, less for a larger area. */
export function draw(c: CanvasRenderingContext2D, tiles: Tile[], width: number, height: number, part: number, colors: typeof LIGHT, font: string) {
  c.fillStyle = colors.land;
  c.fillRect(0, 0, width, height);
  c.lineJoin = c.lineCap = "round";
  const path = (layer: string, wanted: (s: Shape) => boolean) => {
    const p = new Path2D();
    for (const t of tiles)
      for (const s of t.layers[layer] ?? [])
        if (wanted(s)) for (const l of s.lines) for (let i = 0; i < l.length; i += 2) p[i ? "lineTo" : "moveTo"](l[i] + t.left, l[i + 1] + t.top);
    return p;
  };
  const fill = (color: string, p: Path2D) => ((c.fillStyle = color), c.fill(p));
  const line = (color: string, w: number, p: Path2D) => ((c.strokeStyle = color), (c.lineWidth = w), c.stroke(p));

  fill(colors.green, path("landcover", (s) => GREEN.test(String(s.tags.class))));
  fill(colors.green, path("landuse", (s) => GREEN.test(String(s.tags.class))));
  fill(colors.water, path("water", (s) => s.tags.brunnel !== "tunnel"));
  line(colors.water, 2, path("waterway", (s) => s.tags.brunnel !== "tunnel"));
  fill(colors.house, path("building", () => true));

  const roads = ROADS.map(([name, w], i) => ({
    // Only the paths stay thin.
    width: Math.max(1, w * part),
    main: i > 4,
    small: i < 2,
    path: path("transportation", (s) => s.type === 2 && s.tags.class === name && s.tags.brunnel !== "tunnel"),
  }));
  fill(colors.road, path("transportation", (s) => s.type === 3 && s.tags.class !== "pier"));
  for (const r of roads) if (!r.small) line(r.main ? colors.mainEdge : colors.edge, r.width + 1.5, r.path);
  const rail = path("transportation", (s) => s.type === 2 && s.tags.class === "rail" && s.tags.brunnel !== "tunnel");
  line(colors.rail, 1.5, rail);
  for (const r of roads) line(r.main ? colors.main : colors.road, r.width, r.path);

  // Names, the important ones first. One that would touch another is left out, and so is one under the pin.
  const taken: number[][] = [[width / 2 - 20, height / 2 - 44, width / 2 + 20, height / 2 + 6], [width - 190, height - 18, width, height]];
  const write = (name: string, x: number, y: number, angle: number, size: number, weight: number, color: string) => {
    c.font = `${weight} ${size}px ${font}`;
    const w = c.measureText(name).width / 2 + 3;
    const [dx, dy] = [Math.abs(Math.cos(angle)) * w + Math.abs(Math.sin(angle)) * size * 0.6, Math.abs(Math.sin(angle)) * w + Math.abs(Math.cos(angle)) * size * 0.6];
    const box = [x - dx, y - dy, x + dx, y + dy];
    if (box[0] < 0 || box[1] < 0 || box[2] > width || box[3] > height || taken.some((o) => box[0] < o[2] && box[2] > o[0] && box[1] < o[3] && box[3] > o[1])) return false;
    taken.push(box);
    c.save();
    c.translate(x, y);
    c.rotate(angle);
    c.textAlign = "center";
    c.textBaseline = "middle";
    c.lineWidth = 3;
    c.strokeStyle = colors.land;
    c.strokeText(name, 0, 0);
    c.fillStyle = color;
    c.fillText(name, 0, 0);
    c.restore();
    return true;
  };
  const each = (layer: string, use: (s: Shape, t: Tile) => void) => tiles.forEach((t) => t.layers[layer]?.forEach((s) => s.tags.name && use(s, t)));
  const places = ["country", "state", "city", "town", "village", "suburb", "quarter", "neighbourhood", "hamlet"];
  const found: [number, string, number, number][] = [];
  each("place", (s, t) => found.push([places.indexOf(String(s.tags.class)), String(s.tags.name), s.lines[0][0] + t.left, s.lines[0][1] + t.top]));
  for (const [i, name, x, y] of found.sort((a, b) => a[0] - b[0])) if (i >= 0) write(name, x, y, 0, i < 4 ? 15 : i < 6 ? 13 : 12, 600, colors.strong);

  const done = new Set<string>();
  const runs: [number, string, number, number, number, number][] = [];
  each("transportation_name", (s, t) => {
    for (const l of s.lines)
      for (let i = 0; i + 3 < l.length; i += 2) {
        // As far as the street goes straight
        let j = i + 2;
        const angle = Math.atan2(l[j + 1] - l[i + 1], l[j] - l[i]);
        while (j + 3 < l.length && Math.abs(Math.sin(Math.atan2(l[j + 3] - l[j + 1], l[j + 2] - l[j]) - angle)) < 0.25) j += 2;
        const [ax, ay, bx, by] = [l[i] + t.left, l[i + 1] + t.top, l[j] + t.left, l[j + 1] + t.top];
        runs.push([Math.hypot(bx - ax, by - ay), String(s.tags.name), (ax + bx) / 2, (ay + by) / 2, Math.atan2(by - ay, bx - ax), ROADS.findIndex(([n]) => n === s.tags.class)]);
      }
  });
  for (const [length, name, x, y, angle] of runs.sort((a, b) => b[5] - a[5] || b[0] - a[0])) {
    if (done.has(name)) continue;
    c.font = `500 10.5px ${font}`;
    // Never upside down
    if (c.measureText(name).width < length && write(name, x, y, Math.abs(angle) > Math.PI / 2 ? angle + Math.PI : angle, 10.5, 500, colors.text)) done.add(name);
  }
}
