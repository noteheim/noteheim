// Notes from version 0.1 were encrypted by the server, with a key of their own. Apps don't know that key after 0.2, so this
// encrypts them again like all the others. Run it for every account that is older than 0.2, while the server is still 0.2:
//   read -rs NOTEHEIM_PASSWORD; export NOTEHEIM_PASSWORD; node scripts/reseal.mjs https://notes.example.com name
// Only needed once, before scripts/convert.sql. Needs Node 24.7.
import { argon2Sync, createCipheriv, createDecipheriv, createHash, createHmac, randomBytes } from "node:crypto";

const [server, name] = process.argv.slice(2);
const password = process.env.NOTEHEIM_PASSWORD;
if (!server || !name || !password) throw new Error("Usage: NOTEHEIM_PASSWORD=… node scripts/reseal.mjs <address> <name>");

let token;
async function api(method, path, body) {
  const headers = { "content-type": "application/json", ...(token && { authorization: `Bearer ${token}` }) };
  const res = await fetch(new URL(path, server), { method, headers, body: body && JSON.stringify(body) });
  if (!res.ok) throw new Error(`${method} ${path}: ${res.status} ${await res.text()}`);
  return res.status === 204 ? null : res.json();
}

// The same as in web/src/lib/crypto.ts.
const sub = (key, use) => createHmac("sha256", key).update(use).digest();
function seal(key, text, about) {
  const nonce = randomBytes(12);
  const c = createCipheriv("aes-256-gcm", key, nonce).setAAD(Buffer.from(about));
  return Buffer.concat([nonce, c.update(text), c.final(), c.getAuthTag()]).toString("base64");
}
function unseal(key, sealed, about) {
  const b = Buffer.from(sealed, "base64");
  const d = createDecipheriv("aes-256-gcm", key, b.subarray(0, 12)).setAAD(Buffer.from(about)).setAuthTag(b.subarray(-16));
  return Buffer.concat([d.update(b.subarray(12, -16)), d.final()]);
}

const { id, api: version } = await api("GET", "/api/status");
if (version) throw new Error("This server is newer than 0.2, it's too late");
const same = name.trim().replace(/[A-Z]/g, (c) => c.toLowerCase());
const nonce = createHash("sha256").update(`noteheim\n${id}\n${same}`).digest();
const root = argon2Sync("argon2id", { message: password.normalize("NFC"), nonce, parallelism: 1, tagLength: 32, memory: 65536, passes: 3 });
const login = await api("POST", "/api/login", { name, auth: sub(root, "auth").toString("hex"), device: "reseal", native: true });
if (!login.token || !login.key) throw new Error("Sign in with the app or in the browser first");
token = login.token;
try {
  const key = unseal(sub(root, "wrap"), login.key, "key");
  const [notes, old] = [sub(key, "notes"), sub(key, "old notes")];
  let [all, again, before] = [0, 0, ""];
  for (let page = { more: true }; page.more; before = `?before=${page.messages.at(-1)?.created_at}`) {
    page = await api("GET", `/api/messages${before}`);
    for (const m of page.messages) {
      if (!m.data) throw new Error("The server is still encrypting old notes. Try it again in a minute.");
      all++;
      try {
        unseal(notes, m.data, m.id);
      } catch {
        await api("PATCH", `/api/messages/${m.id}`, { data: seal(notes, unseal(old, m.data, m.id), m.id), seq: m.seq });
        again++;
      }
    }
  }
  console.log(`${name}: ${all} notes, ${again} of them encrypted again`);
} finally {
  await api("POST", "/api/logout");
}
