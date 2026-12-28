import { svelte } from "@sveltejs/vite-plugin-svelte";
import { createHash } from "node:crypto";
import { readdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { gzipSync } from "node:zlib";
import { build, defineConfig, type Plugin } from "vite";

const target = ["chrome111", "safari16.4", "firefox114"];

/** Builds the service worker, which knows the files of the app, and adds .gz twins, which the server sends as they are. The desktop app needs neither. */
function finish(): Plugin {
  return {
    name: "finish",
    apply: (_, { command, mode }) => command === "build" && mode !== "desktop",
    async closeBundle() {
      const dist = join(import.meta.dirname, "dist");
      const files = readdirSync(dist, { recursive: true, withFileTypes: true })
        .filter((f) => f.isFile())
        .map((f) => join(f.parentPath, f.name).slice(dist.length + 1));
      const shell = files.filter((f) => !/emoji.*\.json$|icon-|\.webp$|\.map$/.test(f));
      const hash = createHash("sha256");
      for (const f of shell.sort()) hash.update(f).update(readFileSync(join(dist, f)));
      await build({
        configFile: false,
        publicDir: false,
        logLevel: "warn",
        define: {
          __VERSION__: JSON.stringify(hash.digest("hex").slice(0, 12)),
          __FILES__: JSON.stringify(shell.map((f) => (f === "index.html" ? "/" : `/${f}`))),
        },
        build: { target, emptyOutDir: false, rolldownOptions: { input: join(import.meta.dirname, "src/sw.js"), output: { format: "iife", entryFileNames: "sw.js" } } },
      });
      for (const f of [...files, "sw.js"].filter((f) => /\.(js|css|html|json|svg|webmanifest)$/.test(f))) {
        writeFileSync(join(dist, `${f}.gz`), gzipSync(readFileSync(join(dist, f)), { level: 9 }));
      }
    },
  };
}

/** The page only finds out what to load after its first script. What the app and a public link both need starts loading with it. */
const shared: Plugin = {
  name: "shared",
  transformIndexHtml: {
    order: "post",
    handler(_, { bundle }) {
      const chunks = Object.values(bundle ?? {}).filter((c) => c.type === "chunk");
      const needs = (name: string, all = new Set<string>()) => {
        for (const file of chunks.find((c) => c.name === name || c.fileName === name)?.imports ?? []) if (!all.has(file) && !file.includes("/index-") || file.includes("index-client")) needs(file, all.add(file));
        return all;
      };
      const page = needs("Shared");
      return [...needs("app")].filter((f) => page.has(f)).map((f) => ({ tag: "link", attrs: { rel: "modulepreload", crossorigin: true, href: `/${f}` }, injectTo: "head" as const }));
    },
  },
};

export default defineConfig({
  plugins: [svelte(), shared, finish()],
  build: { target, modulePreload: { polyfill: false } },
  server: { proxy: { "/api": { target: "http://localhost:8080", ws: true }, "/files": "http://localhost:8080", "/thumbs": "http://localhost:8080" } },
});
