// Draws web/public/map.webp, a town that doesn't exist. A part of it stands in for a map until somebody wants to load one.
// Usage: node scripts/map.mjs (needs `npm ci` and the Chromium of Playwright in web, and cwebp)
import { execFileSync } from "node:child_process";
import { rmSync } from "node:fs";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const web = fileURLToPath(new URL("../web/", import.meta.url));
const { chromium } = createRequire(web)("@playwright/test");

function draw() {
  const W = 2048, H = 1536, CELL = 74;
  const c = Object.assign(document.body.appendChild(document.createElement("canvas")), { width: W, height: H }).getContext("2d");
  let seed = 11;
  const random = () => ((seed = (seed * 48271) % 2147483647) / 2147483647);
  /** Streets are a grid that is turned and bent, more in some places than in others. */
  const at = (u, v) => {
    const x = u * CELL - 500, y = v * CELL * 0.86 - 500;
    const turn = 0.32 + 0.3 * Math.sin(x / 900 + 0.6) * Math.cos(y / 800);
    const [dx, dy] = [x - W / 2, y - H / 2];
    return [
      W / 2 + dx * Math.cos(turn) - dy * Math.sin(turn) + 34 * Math.sin(y / 170) + 14 * Math.sin(x / 90 + y / 130),
      H / 2 + dx * Math.sin(turn) + dy * Math.cos(turn) + 30 * Math.sin(x / 210 + 1) + 12 * Math.cos(y / 80 + x / 150),
    ];
  };
  const line = (points, width, color, dash = []) => {
    c.beginPath();
    points.forEach(([x, y], i) => (i ? c.lineTo(x, y) : c.moveTo(x, y)));
    Object.assign(c, { lineWidth: width, strokeStyle: color, lineJoin: "round", lineCap: dash.length ? "butt" : "round" });
    c.setLineDash(dash);
    c.stroke();
  };
  const area = (points, color) => {
    c.beginPath();
    points.forEach(([x, y]) => c.lineTo(x, y));
    c.closePath();
    c.fillStyle = color;
    c.fill();
  };
  const range = (from, to, step = 1) => Array.from({ length: Math.floor((to - from) / step) + 1 }, (_, i) => from + i * step);

  const N = 44;
  c.fillStyle = "#efebe2";
  c.fillRect(0, 0, W, H);

  // Blocks: a park, a square of grass, or houses around a yard
  const parks = [[12, 12, 4, 3], [22, 20, 3, 4], [28, 11, 3, 2], [15, 26, 5, 3], [30, 27, 4, 4], [9, 20, 2, 3], [21, 8, 2, 2]];
  const park = (u, v) => parks.some(([a, b, w, h]) => u >= a && u < a + w && v >= b && v < b + h);
  for (let u = 0; u < N; u++)
    for (let v = 0; v < N; v++) {
      if (park(u, v)) continue;
      const kind = random();
      if (kind < 0.06) {
        area([at(u + 0.1, v + 0.1), at(u + 0.9, v + 0.1), at(u + 0.9, v + 0.9), at(u + 0.1, v + 0.9)], "#d9e8c6");
        continue;
      }
      const n = 2 + Math.floor(random() * 3);
      for (const row of [0, 1])
        for (let i = 0; i < n; i++) {
          if (random() < 0.16) continue;
          const [a, b] = [0.15 + (0.7 * i) / n + 0.015, 0.15 + (0.7 * (i + 1)) / n - 0.015];
          const deep = 0.17 + random() * 0.12;
          const [top, bottom] = row ? [0.85 - deep, 0.85] : [0.15, 0.15 + deep];
          area([at(u + a, v + top), at(u + b, v + top), at(u + b, v + bottom), at(u + a, v + bottom)], "#dfd8ca");
        }
    }
  for (const [a, b, w, h] of parks) {
    const edge = [...range(0, w, 0.25).map((i) => at(a + i, b)), ...range(0, h, 0.25).map((i) => at(a + w, b + i)), ...range(0, w, 0.25).map((i) => at(a + w - i, b + h)), ...range(0, h, 0.25).map((i) => at(a, b + h - i))];
    area(edge, "#cfe3b8");
    for (let i = 0; i < w * h * 9; i++) {
      const [x, y] = at(a + 0.2 + random() * (w - 0.4), b + 0.2 + random() * (h - 0.4));
      c.beginPath();
      c.arc(x, y, 3 + random() * 5, 0, 7);
      c.fillStyle = "#bdd7a3";
      c.fill();
    }
    const path = (f) => line(range(0, 1, 0.05).map((t) => at(...f(t))), 3, "#f6f2e6");
    path((t) => [a + w * t, b + h * (0.5 + 0.3 * Math.sin(t * 5))]);
    path((t) => [a + w * (0.45 + 0.25 * Math.sin(t * 4 + 1)), b + h * t]);
  }

  // Small streets with some parts missing, then the river over them, then the big streets with bridges
  const main = (i) => i % 7 === 3;
  const small = [];
  for (let i = 0; i <= N; i++)
    for (let j = 0; j < N; j++)
      for (const across of [true, false]) {
        const [u, v] = across ? [j, i] : [i, j];
        if (main(i) || random() < 0.13) continue;
        if (across ? park(u, v) && park(u, v - 1) : park(u, v) && park(u - 1, v)) continue;
        small.push(range(0, 1, 0.125).map((t) => (across ? at(j + t, i) : at(i, j + t))));
      }
  for (const s of small) line(s, 11, "#ddd6c8");
  for (const s of small) line(s, 8.5, "#ffffff");

  const river = range(-60, W + 60, 12).map((x) => [x, 900 + 210 * Math.sin(x / 420 + 0.5) - x * 0.16 + 40 * Math.sin(x / 150)]);
  line(river, 112, "#f4efe3");
  line(river, 98, "#a9d0e2");
  const pond = range(0, 6.3, 0.15).map((t) => { const [x, y] = at(32, 29); return [x + 74 * Math.cos(t) + 10 * Math.sin(3 * t), y + 46 * Math.sin(t) + 8 * Math.cos(2 * t)]; });
  area(pond, "#a9d0e2");

  const rail = range(-40, H + 40, 12).map((y) => [1560 - y * 0.22 + 120 * Math.sin(y / 520), y]);
  line(rail, 6, "#b3aca0");
  line(rail, 3.5, "#efebe2", [14, 14]);

  const big = range(0, N).filter(main).flatMap((i) => [range(0, N, 0.125).map((t) => at(t, i)), range(0, N, 0.125).map((t) => at(i, t))]);
  for (const s of big) line(s, 19, "#dcc27f");
  for (const s of big) line(s, 15.5, "#fbe5a6");
  const ring = range(-60, W + 60, 12).map((x) => [x, 330 + 90 * Math.sin(x / 510 + 2) + x * 0.09]);
  line(ring, 28, "#d99a3c");
  line(ring, 23.5, "#f6c161");
  line(ring, 2, "#fff3d6");

  // The middle of the town
  const [x, y] = at(24, 17);
  c.beginPath(); c.arc(x, y, 44, 0, 7); c.fillStyle = "#dcc27f"; c.fill();
  c.beginPath(); c.arc(x, y, 42, 0, 7); c.fillStyle = "#fbe5a6"; c.fill();
  c.beginPath(); c.arc(x, y, 26, 0, 7); c.fillStyle = "#cfe3b8"; c.fill();
}

const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 2048, height: 1536 } });
await page.setContent("<style>* { margin: 0; display: block }</style>");
await page.evaluate(draw);
await page.locator("canvas").screenshot({ path: `${web}map.png` });
await browser.close();
execFileSync("cwebp", ["-quiet", "-q", "40", "-m", "6", "-sharp_yuv", `${web}map.png`, "-o", `${web}public/map.webp`]);
rmSync(`${web}map.png`);
