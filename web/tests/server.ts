import { test as base, type Browser, type Page } from "@playwright/test";
import { spawn, type ChildProcess } from "node:child_process";
import { createHmac, randomBytes, randomUUID } from "node:crypto";
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync } from "node:fs";
import { createServer } from "node:net";
import { networkInterfaces, tmpdir } from "node:os";
import { join } from "node:path";
import { newKey, Notes, unwrapKey, wrapKey } from "../src/lib/crypto";
import { fromPassword } from "../src/lib/password";

const build = (kind: string) => join(import.meta.dirname, "../../server/target", kind, "noteheim");
const binary = [build("debug"), build("release")].find(existsSync)!;

/**
 * With an address in CLOUD the tests run against the hosted service, started locally with `wrangler dev`, whose output
 * goes to the file CLOUD_LOG. The codes from the e-mails are read from there. Tests that need the server's disk, its
 * command line or a server that stops are skipped.
 */
export const { CLOUD, CLOUD_LOG } = process.env;

export const address = () => ({ "CF-Connecting-IP": `10.${[...randomBytes(3)].join(".")}` });

/** A real server with its own empty database, for one test. In the cloud it's an account. */
export class Server {
  name = CLOUD ? `me-${randomUUID()}@example.com` : "me";
  /** Everything is counted by address, and all tests have the same one. */
  headers = CLOUD ? address() : undefined;
  dir = mkdtempSync(join(tmpdir(), "noteheim-web-"));
  host = "localhost";
  /** A plain http:// address, not localhost, which browsers trust. */
  onNetwork() {
    base.skip(!!CLOUD, "the cloud has one address");
    this.host = Object.values(networkInterfaces()).flat().find((i) => i!.family === "IPv4" && !i!.internal)!.address;
  }
  port = 0;
  child?: ChildProcess;
  get url() {
    if (CLOUD) return CLOUD;
    return `http://${this.host}:${this.port}`;
  }
  /** False without an account from the environment, for a database that already has one. In the cloud it's the account's number. */
  account: boolean | number = true;
  async start() {
    if (CLOUD) return this.signUp();
    this.port ||= await new Promise<number>((resolve) => {
      const s = createServer().listen(0, () => {
        const { port } = s.address() as { port: number };
        s.close(() => resolve(port));
      });
    });
    const env = { ...process.env, NOTEHEIM_DATA: this.dir, NOTEHEIM_PORT: `${this.port}`, ...(this.account && { NOTEHEIM_USER: "me", NOTEHEIM_PASSWORD: "password1" }) };
    this.child = spawn(binary, { env, stdio: "ignore" });
    while (!(await fetch(`${this.url}/api/status`).then((r) => r.ok, () => false))) await new Promise((r) => setTimeout(r, 20));
  }
  private async signUp() {
    const { name } = this;
    const post = async (path: string, body: object) => {
      const res = await fetch(this.url + path, { method: "POST", headers: { "Content-Type": "application/json", ...this.headers }, body: JSON.stringify(body) });
      if (!res.ok) throw new Error(`${path}: ${await res.text()}`);
      return res.json() as Promise<any>;
    };
    const { id } = await (await fetch(`${this.url}/api/status`)).json();
    await post("/api/signup", { email: name, human: "test" });
    const { auth } = await fromPassword(id, name, "password1");
    const { token, user } = await post("/api/setup", { name, code: await this.code(), auth, native: true });
    this.account = user.id;
    // The first device of the test creates the key, like with a new server.
    await fetch(`${this.url}/api/logout`, { method: "POST", headers: { Authorization: `Bearer ${token}` } });
  }
  /** What Paddle sends after a payment. Public links need it, and on a server of your own nothing. */
  async pay(plan: "plus" | "power" | "power_year" | "free" = "plus") {
    if (!CLOUD) return;
    const data = {
      id: `sub_${this.name}`, status: plan === "free" ? "canceled" : "active", customer_id: "ctm_1", custom_data: { account: String(this.account) },
      items: [{ price: { id: `pri_${plan}` } }], current_billing_period: { ends_at: new Date(Date.now() + 30 * 86400_000) }, scheduled_change: null,
    };
    const body = JSON.stringify({ event_type: "subscription.updated", occurred_at: new Date(), data });
    const ts = Math.floor(Date.now() / 1000);
    const h1 = createHmac("sha256", "only-for-development").update(`${ts}:${body}`).digest("hex");
    const res = await fetch(`${this.url}/hooks/paddle`, { method: "POST", headers: { "Paddle-Signature": `ts=${ts};h1=${h1}` }, body });
    if (!res.ok) throw new Error(await res.text());
  }
  /** From the newest e-mail to this account, or to another address. */
  async code(name = this.name, not = "") {
    for (let i = 0; i < 100; i++) {
      const found = readFileSync(CLOUD_LOG!, "utf8").split("E-mail to ").findLast((m) => m.startsWith(`${name.toLowerCase()}: `));
      const code = /(\d{6}) is your/.exec(found ?? "")?.[1];
      if (code && code !== not) return code;
      await new Promise((r) => setTimeout(r, 50));
    }
    throw new Error(`no e-mail to ${name}`);
  }
  async stop() {
    base.skip(!!CLOUD, "the cloud can't be stopped");
    await this.kill();
  }
  async kill() {
    const { child } = this;
    this.child = undefined;
    if (!child) return;
    const gone = new Promise((r) => child.once("exit", r));
    child.kill("SIGKILL");
    await gone;
  }
  /** Runs a command next to the server, like `docker exec`. */
  async command(args: string[], input: string) {
    base.skip(!!CLOUD, "the cloud has no command line");
    const child = spawn(binary, args, { env: { ...process.env, NOTEHEIM_DATA: this.dir }, stdio: ["pipe", "ignore", "inherit"] });
    child.stdin.end(input);
    return new Promise((r) => child.once("exit", r));
  }
  /** Everything the server has on its disk. */
  disk() {
    base.skip(!!CLOUD, "the cloud has no disk");
    const files = readdirSync(this.dir, { recursive: true, withFileTypes: true }).filter((f) => f.isFile());
    return Buffer.concat(files.map((f) => readFileSync(join(f.parentPath, f.name))));
  }
  /** Another device, signed in. */
  async device(browser: Browser, options = {}): Promise<Page> {
    const page = await (await browser.newContext(options)).newPage();
    await page.goto(this.url);
    await this.signIn(page);
    await page.getByLabel("Note", { exact: true }).waitFor();
    return page;
  }
  async signIn(page: Page, password = "password1") {
    const name = page.getByLabel(CLOUD ? "E-mail" : "Name");
    if (CLOUD) {
      const first = page.getByRole("button", { name: "Create free account" });
      await first.or(name).waitFor();
      if (await first.isVisible()) await page.getByRole("button", { name: "Sign in" }).click();
    }
    await name.fill(this.name);
    await page.getByLabel("Password").fill(password);
    await page.getByRole("button", { name: "Sign in" }).click();
  }
  /** From the first screen of the desktop app, or from where it asks for the address again. */
  async connect(page: Page) {
    const address = page.getByLabel("Server address");
    const own = page.getByRole("button", { name: "Use my own server" });
    await address.or(own).waitFor();
    if (await own.isVisible()) await own.click();
    await address.fill(this.url);
    await page.getByRole("button", { name: "Continue" }).click();
  }
  /** A device without a browser. */
  async client(device = "") {
    let token = "";
    const call = async (method: string, path: string, body?: object | Uint8Array<ArrayBuffer>) => {
      const raw = body instanceof Uint8Array;
      const headers = { ...(!raw && { "Content-Type": "application/json" }), ...this.headers, ...(token && { Authorization: `Bearer ${token}` }) };
      const res = await fetch(this.url + path, { method, headers, body: raw ? body : body && JSON.stringify(body) });
      if (!res.ok) throw new Error(`${method} ${path}: ${res.status} ${await res.text()}`);
      return res.headers.get("content-type")?.includes("json") ? res.json() : null;
    };
    const { auth, wrap } = await fromPassword((await call("GET", "/api/status")).id, this.name, "password1");
    const session = await call("POST", "/api/login", { name: this.name, auth, device, native: true });
    token = session.token;
    const key = session.key ? unwrapKey(wrap, session.key) : newKey();
    if (!session.key) await call("PUT", "/api/key", { key: wrapKey(wrap, key) });
    return { call, auth, notes: new Notes(key) };
  }
  /** Adds messages without a browser. */
  async seed(count: number, body = (i: number) => `message ${i}.`) {
    const { call, notes } = await this.client();
    const messages = Array.from({ length: count }, (_, i) => {
      const id = crypto.randomUUID();
      return { id, data: notes.seal(id, { body: body(i), files: [] }) };
    });
    for (let i = 0; i < count; i += 200) await call("PUT", "/api/messages", { messages: messages.slice(i, i + 200) });
  }
}

export const test = base.extend<{ server: Server }>({
  server: async ({ browser }, use) => {
    const server = new Server();
    const { newContext } = browser;
    if (CLOUD) browser.newContext = (options) => newContext.call(browser, { extraHTTPHeaders: server.headers, ...options });
    await server.start();
    await use(server);
    browser.newContext = newContext;
    // Otherwise the next failure in this browser shows a page of this test.
    await Promise.all(browser.contexts().map((c) => c.close()));
    await server.kill();
    rmSync(server.dir, { recursive: true, force: true });
  },
});
