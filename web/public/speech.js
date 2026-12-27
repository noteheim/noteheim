// Turns speech into text on this device. A worker around tinyasr (github.com/dkaraush/tinyasr), which the page downloads
// and checks first. The same file runs in the web app, the desktop app and a WebView of the Android app.
//
// The WebAssembly can only compute. The one thing it can call is a clock, so sound and text can't leave through it.
//
//   it says  { type: "hello", relaxed }         which of the two builds this browser can run, before anything is downloaded
//   page     { type: "init", wasm, lid, vad, para? }  the engine, the language detector, the speech detector, paragraphs
//   it says  { type: "ready" }
//   page     { type: "listen", pcm, langs }     mono 16 kHz in a Float32Array, and codes like ["sk", "en"]
//   it says  { type: "lang", lang }             "" when nobody speaks
//   page     { type: "read", lang, model? }     the model is only needed when it isn't the one from the last time
//   it says  { type: "progress", part } ...     then { type: "text", text }
//
// Anything can be answered with { type: "error", message }. One request at a time. Files can be gzipped. To cancel, or to
// give the memory back, terminate the worker.
const RATE = 16000;
/** Pushed at once. Between two of them the text so far is read. */
const PIECE = 5 * RATE;

let x; // the engine's functions
let clock = () => performance.now() / 1000;
let lid = 0;
let vad;
let para;
let model = 0;
let pcm;

const text = (p) => {
  if (!p) return "";
  const all = new Uint8Array(x.memory.buffer);
  return new TextDecoder().decode(all.subarray(p, all.indexOf(0, p)));
};

/** Lends bytes to the engine while `f` runs. Its memory can move, so views of it are never kept. */
function lend(bytes, f) {
  const p = x.tinyasr_alloc(bytes.byteLength);
  if (!p) throw new Error("Not enough memory");
  new Uint8Array(x.memory.buffer).set(new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength), p);
  try {
    return f(p, bytes.byteLength);
  } finally {
    x.tinyasr_dealloc(p, bytes.byteLength);
  }
}
const word = (s, f) => lend(new TextEncoder().encode(`${s}\0`), f);

/** For what gives back 0 and a reason when it fails. */
const made = (f) =>
  lend(new Uint8Array(512), (err, n) => {
    const p = f(err, n);
    if (!p) throw new Error(text(err) || "The speech model doesn't fit this version");
    return p;
  });

async function unzip(data) {
  const bytes = new Uint8Array(data);
  if (bytes[0] !== 0x1f || bytes[1] !== 0x8b) return bytes;
  return new Uint8Array(await new Response(new Blob([bytes]).stream().pipeThrough(new DecompressionStream("gzip"))).arrayBuffer());
}

async function init(m) {
  ({ instance: { exports: x } } = await WebAssembly.instantiate(await unzip(m.wasm), { env: { now: () => clock() } }));
  vad = await unzip(m.vad);
  para = m.para && (await unzip(m.para));
  lid = lend(await unzip(m.lid), (p, n) => x.tinylid_load(p, n));
  if (!lid || lend(vad, (p, n) => x.tinylid_set_vad(lid, p, n))) throw new Error("The speech model doesn't fit this version");
}

/** How many samples of somebody speaking there are. Without the noise, the music and the silence. */
const speech = (part) => lend(part, (p) => lend(new Uint8Array(part.byteLength), (out) => Number(x.tinylid_speech(lid, p, part.length, out))));

/** Up to the last word. In a long silence at the end, the models write words that nobody said. */
function trimmed(all) {
  let end = all.length;
  // Two seconds at a time but only one further, so that a word between two of them is heard whole.
  while (end > 0 && speech(all.subarray(Math.max(0, end - 2 * RATE), end)) <= 0) end -= RATE;
  return all.subarray(0, Math.max(0, end));
}

function listen(langs) {
  pcm = trimmed(pcm);
  if (!pcm.length) return "";
  // It hears only the first 30 s of speech, a minute of the recording is enough.
  return word(langs.join(","), (l) =>
    lend(new Uint8Array(32), (out, n) => lend(pcm.subarray(0, 60 * RATE), (p, bytes) => (x.tinylid_detect(lid, p, bytes / 4, l, out, n, 0) === 1 ? text(out) : ""))),
  );
}

function load(bytes) {
  if (model) x.tinyasr_free(model); // two at once would be too much for a phone
  model = 0;
  model = lend(bytes, (a, an) => lend(vad, (v, vn) => made((err, n) => x.tinyasr_load(a, an, v, vn, err, n))));
  // Without it there are only no paragraphs.
  if (para) lend(para, (p, pn) => lend(new Uint8Array(512), (err, n) => x.tinyasr_set_para(model, p, pn, err, n)));
}

function read(lang) {
  const file = made((err, n) => word(lang, (l) => x.tinyasr_file_new(model, l, 0, err, n)));
  let out = "";
  const drain = () => {
    for (let p; (p = x.tinyasr_file_next(file)); ) for (const w of JSON.parse(text(p))) out += (out && !w.join && !out.endsWith("\n") ? " " : "") + w.text;
  };
  try {
    for (let at = 0; at < pcm.length; at += PIECE) {
      const piece = pcm.subarray(at, at + PIECE);
      lend(piece, (p) => x.tinyasr_file_push(file, p, piece.length));
      drain();
      postMessage({ type: "progress", part: Math.max(0, x.tinyasr_file_position(file)) / (pcm.length / RATE) });
    }
    x.tinyasr_file_finish(file);
    drain();
  } finally {
    x.tinyasr_file_free(file);
  }
  return out.trim();
}

let last = Promise.resolve();
addEventListener("message", ({ data: m }) => {
  last = last.then(async () => {
    try {
      if (m.type === "init") (await init(m), postMessage({ type: "ready" }));
      else if (m.type === "listen") ((pcm = m.pcm), postMessage({ type: "lang", lang: listen(m.langs) }));
      else if (m.type === "read") {
        if (m.model) load(await unzip(m.model));
        const result = read(m.lang);
        pcm = undefined;
        postMessage({ type: "text", text: result });
      }
    } catch (e) {
      postMessage({ type: "error", message: String(e?.message ?? e) });
    }
  });
});

/** A function with one of the newer instructions, which are a third faster here. Safari doesn't have them. */
const RELAXED = [0, 97, 115, 109, 1, 0, 0, 0, 1, 5, 1, 96, 0, 1, 123, 3, 2, 1, 0, 10, 15, 1, 13, 0, 65, 1, 253, 15, 65, 2, 253, 15, 253, 128, 2, 11];
postMessage({ type: "hello", relaxed: WebAssembly.validate(new Uint8Array(RELAXED)) });
