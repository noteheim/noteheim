// Writes latest.json, which update checks read. Fails when a file or a signature is missing.
// Usage: node scripts/latest.mjs <folder with the release files> <version>
import { readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { basename, join } from "node:path";

const [folder, version] = process.argv.slice(2);
const releases = "https://github.com/noteheim/noteheim/releases";
const found = new Map(readdirSync(folder, { recursive: true }).map((f) => [basename(f), join(folder, f)]));

function file(name, signed = true) {
  for (const f of signed ? [name, `${name}.sig`] : [name])
    if (!found.has(f) || !statSync(found.get(f)).size) throw new Error(`Missing ${f}`);
  return { url: `${releases}/download/v${version}/${name}`, signature: signed ? readFileSync(found.get(`${name}.sig`), "utf8").trim() : "" };
}

// Installed apps and servers ask for these names, so they have to stay, also when an app is replaced by a different one.
// Flatpak is not here, because it updates from its repository (scripts/packages.sh).
const platforms = {
  "server-x86_64": file("noteheim-server_x86_64"),
  "server-aarch64": file("noteheim-server_aarch64"),
  "windows-x86_64": file("Noteheim_x64-setup.exe"),
  "darwin-universal": file("Noteheim.app.tar.gz"),
  "linux-x86_64-deb": file("Noteheim_amd64.deb"),
  "linux-aarch64-deb": file("Noteheim_arm64.deb"),
  "linux-x86_64-rpm": file("Noteheim.x86_64.rpm"),
  "linux-aarch64-rpm": file("Noteheim.aarch64.rpm"),
  android: file("Noteheim.apk", false), // Android checks its own signature
};

if (!/^\d+\.\d+\.\d+$/.test(version)) throw new Error(`"${version}" is not a version`);
writeFileSync(join(folder, "latest.json"), JSON.stringify({ version, platforms }, null, 2));
