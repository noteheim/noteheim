/* Cuts short pieces out of a long sound, so that the browser can decode each of them alone. Only the index and the pieces are read, never the whole file. */

/** `at` is from 0 to 1, `share` is how much of the sound the piece has. */
type Cut = (at: number, share: number) => Blob | Promise<Blob>;
type Bytes = Uint8Array<ArrayBuffer>;

const read = async (file: Blob, from: number, to: number): Promise<Bytes> => new Uint8Array(await file.slice(from, to).arrayBuffer());
const view = (b: Bytes) => new DataView(b.buffer, b.byteOffset, b.byteLength);
const text = (b: Bytes, from: number, length = 4) => String.fromCharCode(...b.subarray(from, from + length));

export async function cutter(file: Blob): Promise<Cut> {
  const start = await read(file, 0, 12);
  if (text(start, 4) === "ftyp") return mp4(file);
  if (text(start, 0) === "RIFF") return wav(file);
  if (text(start, 0) === "OggS") return timed(file, page);
  if (text(start, 0) === "fLaC") return timed(file, frame, flacHead(await read(file, 0, 42)));
  if (view(start).getUint32(0) === 0x1a45dfa3) return timed(file, cluster);
  return frames(file, text(start, 0, 3) === "ID3" ? 10 + ((start[6] << 21) | (start[7] << 14) | (start[8] << 7) | start[9]) : 0);
}

/* MP3 and AAC: every frame can be decoded alone, but Firefox wants one right at the start. */

const RATES = [44100, 48000, 32000];
const BITS = [[0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320], [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]];

/** The length of the frame that starts here, 0 if there is none. */
function frameLength(b: Bytes, at: number) {
  if (b[at] !== 0xff || at + 6 > b.length) return 0;
  if ((b[at + 1] & 0xf6) === 0xf0) return ((b[at + 3] & 3) << 11) | (b[at + 4] << 3) | (b[at + 5] >> 5); // AAC
  if ((b[at + 1] & 0xe6) !== 0xe2) return 0; // only layer 3
  const version = (b[at + 1] >> 3) & 3; // 3 is MPEG 1, 2 is MPEG 2, 0 is MPEG 2.5
  const rate = RATES[(b[at + 2] >> 2) & 3] / [4, NaN, 2, 1][version];
  const bits = BITS[version === 3 ? 0 : 1][b[at + 2] >> 4] * 1000;
  return Math.floor(((version === 3 ? 144 : 72) * bits) / rate) + ((b[at + 2] >> 1) & 1) || 0;
}

/** `from` is after the cover picture. */
function frames(file: Blob, from: number): Cut {
  // ponytail: assumes that every second has the same size, a variable bitrate moves the bars a little
  return async (at, share) => {
    const place = from + Math.floor(at * (file.size - from));
    const b = await read(file, place, place + share * (file.size - from));
    for (let i = b.indexOf(0xff); i >= 0; i = b.indexOf(0xff, i + 1)) {
      // The same bytes can be in the middle of a frame, but not three times at the right distance.
      const second = i + frameLength(b, i);
      const third = second + frameLength(b, second);
      if (second > i && third > second && frameLength(b, third)) return new Blob([b.subarray(i)]);
    }
    return new Blob([b]);
  };
}

async function wav(file: Blob): Promise<Cut> {
  let format: Bytes | undefined;
  for (let at = 12; ; ) {
    const head = await read(file, at, at + 8);
    const size = view(head).getUint32(4, true);
    if (text(head, 0) === "fmt ") format = await read(file, at, at + 8 + size);
    if (text(head, 0) === "data" && format) {
      const from = at + 8;
      const block = view(format).getUint16(20, true);
      const all = Math.min(size, file.size - from);
      return (at, share) => {
        const place = from + Math.floor((at * all) / block) * block;
        const length = Math.ceil((share * all) / block) * block;
        const number = (n: number) => new Uint32Array([n]);
        return new Blob(["RIFF", number(12 + format!.length + length), "WAVE", format!, "data", number(length), file.slice(place, place + length)]);
      };
    }
    at += 8 + size + (size % 2);
  }
}

/* Ogg, WebM and FLAC: parts that say when they are, and a head that is needed for all of them. */

interface Part {
  at: number;
  time: number;
}
/** The first part that starts in these bytes. */
type Find = (b: Bytes, from: number) => Part | undefined;

function* places(b: Bytes, first: number, second: number, from: number) {
  for (let i = b.indexOf(first, from); i >= 0; i = b.indexOf(first, i + 1)) if ((b[i + 1] & 0xfe) === (second & 0xfe)) yield i;
}

/** Its time is where it ends. Pages of the head have no time. */
const page: Find = (b, from) => {
  for (const at of places(b, 0x4f, 0x67, from)) {
    if (at + 14 > b.length) return;
    const time = text(b, at) === "OggS" ? Number(view(b).getBigInt64(at + 6, true)) : 0;
    if (time > 0) return { at, time };
  }
};

const cluster: Find = (b, from) => {
  for (const at of places(b, 0x1f, 0x43, from)) {
    if (at + 32 > b.length) return;
    if (view(b).getUint32(at) !== 0x1f43b675) continue;
    let i = at + 5 + Math.clz32(b[at + 4]) - 24; // after the size
    if (b[i] === 0xbf) i += 6; // a checksum
    if (b[i] !== 0xe7) continue;
    return { at, time: b.subarray(i + 2, i + 2 + (b[i + 1] & 15)).reduce((all, x) => all * 256 + x, 0) };
  }
};

const frame: Find = (b, from) => {
  for (const at of places(b, 0xff, 0xf8, from)) {
    if (at + 16 > b.length) return;
    // The number is written like a character in UTF-8, and a checksum is after it.
    const more = Math.max(1, Math.clz32(~(b[at + 4] << 24))) - 1;
    const end = at + 5 + more + ([0, 0, 0, 0, 0, 0, 1, 2][b[at + 2] >> 4] ?? 0) + ([1, 2, 2][(b[at + 2] & 15) - 12] ?? 0);
    let sum = 0;
    for (let i = at; i < end; i++) {
      sum ^= b[i];
      for (let bit = 0; bit < 8; bit++) sum = (sum << 1) ^ (sum & 128 ? 0x107 : 0);
    }
    if (sum !== b[end]) continue;
    let time = more ? b[at + 4] & (63 >> more) : b[at + 4];
    for (let i = 1; i <= more; i++) time = time * 64 + (b[at + 4 + i] & 63);
    return { at, time };
  }
};

/** Without the length, which would be wrong for a piece. */
function flacHead(b: Bytes) {
  b[4] = 0x80; // nothing else follows
  b[21] &= 0xf0;
  return b.fill(0, 22, 26);
}

async function timed(file: Blob, find: Find, head?: Bytes): Promise<Cut> {
  const WINDOW = 1 << 18;
  /** The first part after this place. */
  async function next(from: number, until = file.size): Promise<Part | undefined> {
    for (; from < until; from += WINDOW) {
      const found = find(await read(file, from, from + WINDOW + 64), 0);
      if (found) return { ...found, at: from + found.at };
    }
  }
  /** The last part between two places that isn't later than `time`. */
  async function scan(from: number, to: number, time = Infinity) {
    let last: Part | undefined;
    const b = await read(file, from, to + 64);
    for (let p = find(b, 0); p && p.time <= time && from + p.at < to; p = find(b, p.at + 1)) last = { at: from + p.at, time: p.time };
    return last;
  }

  const first = await next(0);
  if (!first) throw new Error("nothing in it");
  let last: Part | undefined;
  for (let to = file.size; !last; to -= WINDOW) last = await scan(Math.max(first.at, to - WINDOW), to);
  const start = head ?? file.slice(0, first.at);
  const all = last.time - first.time;

  async function seek(time: number, low: Part) {
    let high = file.size;
    while (high - low.at > WINDOW) {
      const middle = Math.floor((low.at + high) / 2);
      const found = await next(middle, high);
      if (found && found.at < high && found.time <= time) low = found;
      else high = middle;
    }
    return (await scan(low.at, high, time)) ?? low;
  }
  return async (at, share) => {
    const from = await seek(first.time + at * all, first);
    const to = await seek(first.time + (at + share) * all, from);
    return new Blob([start, file.slice(from.at, (await next(to.at + 1))?.at ?? file.size)]);
  };
}

/* MP4: a table says where every sample is. A piece is a small MP4 with a table of its own. */

interface Box {
  type: string;
  from: number;
  to: number;
}
interface Sample {
  at: number;
  size: number;
}

const inside = (b: Bytes, from = 8, to = b.length) => {
  const found: Record<string, Bytes[]> = {};
  for (let at = from; at + 8 <= to; ) {
    const size = view(b).getUint32(at);
    if (size < 8) break;
    (found[text(b, at + 4)] ??= []).push(b.subarray(at, at + size));
    at += size;
  }
  return found;
};
const numbers = (...n: number[]) => {
  const b = new Uint8Array(n.length * 4);
  n.forEach((x, i) => view(b).setUint32(i * 4, x));
  return b;
};
function box(type: string, ...parts: Bytes[]) {
  const b = new Uint8Array(parts.reduce((all, p) => all + p.length, 8));
  b.set(numbers(b.length)), b.set(new TextEncoder().encode(type), 4);
  let at = 8;
  for (const p of parts) b.set(p, at), (at += p.length);
  return b;
}

async function mp4(file: Blob): Promise<Cut> {
  const boxes: Box[] = [];
  for (let from = 0; from + 8 <= file.size; ) {
    const head = view(await read(file, from, from + 16));
    const short = head.getUint32(0);
    const to = short === 1 ? from + Number(head.getBigUint64(8)) : short ? from + short : file.size;
    if (to <= from) break;
    boxes.push({ type: text(new Uint8Array(head.buffer), 4), from, to });
    from = to;
  }
  const { from, to } = boxes.find((b) => b.type === "moov")!;
  const all = inside(await read(file, from, to));
  const track = all.trak.map((t) => {
    const trak = inside(t);
    const mdia = inside(trak.mdia[0]);
    return { trak, mdia, minf: inside(mdia.minf[0]) };
  }).find((t) => text(t.mdia.hdlr[0], 16) === "soun")!;
  const table = inside(track.minf.stbl[0]);

  function small(samples: Sample[], step: number) {
    const head = (place: number) => {
      const stbl = box("stbl", table.stsd[0], box("stts", numbers(0, 1, samples.length, step)), box("stsc", numbers(0, 1, 1, samples.length, 1)),
        box("stsz", numbers(0, 0, samples.length, ...samples.map((s) => s.size))), box("stco", numbers(0, 1, place)));
      const minf = box("minf", ...[track.minf.smhd, track.minf.dinf].flatMap((b) => b?.slice(0, 1) ?? []), stbl);
      return box("moov", all.mvhd[0], box("trak", track.trak.tkhd[0], box("mdia", track.mdia.mdhd[0], track.mdia.hdlr[0], minf)));
    };
    const kind = box("ftyp", new TextEncoder().encode("isom"), numbers(0), new TextEncoder().encode("isommp42"));
    const length = samples.reduce((sum, s) => sum + s.size, 8);
    return new Blob([kind, head(kind.length + head(0).length + 8), numbers(length), "mdat", ...samples.map((s) => file.slice(s.at, s.at + s.size))]);
  }

  const parts = boxes.filter((b) => b.type === "moof");
  if (parts.length) {
    const [tkhd] = track.trak.tkhd;
    const id = view(tkhd).getUint32(tkhd[8] ? 28 : 20);
    // A recorder writes that the track has no length, and Safari on a Mac doesn't decode that. This means it isn't known.
    if (tkhd[8]) tkhd.fill(0xff, 36, 44);
    else tkhd.fill(0xff, 28, 32);
    const usual = inside(all.mvex[0]).trex.map(view).find((t) => t.getUint32(12) === id)!;
    return async (at, share) => {
      const first = Math.floor(at * parts.length);
      const found = [];
      for (const part of parts.slice(first, first + Math.ceil(share * parts.length))) found.push(fragment(await read(file, part.from, part.to), part.from, id, usual));
      return small(found.flatMap((f) => f.samples), found[0].step);
    };
  }

  const [times, runs, sizes] = [table.stts[0], table.stsc[0], table.stsz[0]].map(view);
  const wide = !table.stco;
  const chunks = view((table.stco ?? table.co64)[0]);
  const count = sizes.getUint32(16);
  if (count > 5e6) throw new Error("too many samples");
  const size = (i: number) => sizes.getUint32(12) || sizes.getUint32(20 + i * 4);
  const starts = new Float64Array(count);
  for (let chunk = 0, run = 0, i = 0; chunk < chunks.getUint32(12) && i < count; chunk++) {
    if (run + 1 < runs.getUint32(12) && runs.getUint32(16 + (run + 1) * 12) === chunk + 1) run++;
    let at = wide ? Number(chunks.getBigUint64(16 + chunk * 8)) : chunks.getUint32(16 + chunk * 4);
    for (let n = runs.getUint32(20 + run * 12); n && i < count; n--, i++) (starts[i] = at), (at += size(i));
  }
  return (at, share) => {
    const first = Math.floor(at * count);
    const n = Math.min(count - first, Math.ceil(share * count));
    // ponytail: assumes that every sample is as long as the first one, which is so for sound apart from the last one
    return small(Array.from({ length: n }, (_, i) => ({ at: starts[first + i], size: size(first + i) })), times.getUint32(20));
  };
}

/** Where the samples of a track are in a part written by a recorder. `usual` has what the part doesn't say. */
function fragment(moof: Bytes, start: number, id: number, usual: DataView) {
  const samples: Sample[] = [];
  let step = usual.getUint32(20);
  for (const traf of inside(moof).traf.map((t) => inside(t))) {
    const head = view(traf.tfhd[0]);
    if (head.getUint32(12) !== id) continue;
    const has = head.getUint32(8);
    let i = 16;
    const base = has & 1 ? Number(head.getBigUint64((i += 8) - 8)) : start;
    if (has & 2) i += 4;
    if (has & 8) step = head.getUint32((i += 4) - 4);
    const same = has & 16 ? head.getUint32(i) : usual.getUint32(24);
    let at = base;
    for (const run of traf.trun.map(view)) {
      const has = run.getUint32(8);
      let i = 16;
      if (has & 1) at = base + run.getInt32((i += 4) - 4);
      if (has & 4) i += 4;
      if (has & 0x100) step = run.getUint32(i);
      for (let n = run.getUint32(12); n; n--) {
        if (has & 0x100) i += 4;
        const size = has & 0x200 ? run.getUint32((i += 4) - 4) : same;
        if (has & 0x400) i += 4;
        if (has & 0x800) i += 4;
        samples.push({ at, size });
        at += size;
      }
    }
  }
  return { samples, step };
}
