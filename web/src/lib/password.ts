import { argon2idAsync } from "@noble/hashes/argon2.js";
import { sha256 } from "@noble/hashes/sha2.js";
import { bytesToHex } from "@noble/hashes/utils.js";
import { argon2id } from "hash-wasm";
import { sub, utf8 } from "./crypto";

export interface PasswordKeys {
  auth: string;
  wrap: Uint8Array;
}

/**
 * In WebAssembly, because JavaScript took 12 seconds in WebKit on a plain http:// address (0.6 on localhost).
 * JavaScript is for browsers without WebAssembly, like Safari in Lockdown Mode.
 */
async function stretch(password: string, salt: Uint8Array) {
  const pass = utf8(password);
  try {
    return await argon2id({ password: pass, salt, memorySize: 65536, iterations: 3, parallelism: 1, hashLength: 32, outputType: "binary" });
  } catch {
    return argon2idAsync(pass, salt, { m: 65536, t: 3, p: 1, dkLen: 32 });
  }
}

/** Slow on purpose. `server` is the id from /api/status. */
export async function fromPassword(server: string, name: string, password: string): Promise<PasswordKeys> {
  // Only A-Z, because that is how the server compares names.
  const same = name.trim().replace(/[A-Z]/g, (c) => c.toLowerCase());
  const salt = sha256(utf8(`noteheim\n${server}\n${same}`));
  const root = await stretch(password.normalize("NFC"), salt);
  return { auth: bytesToHex(sub(root, "auth")), wrap: sub(root, "wrap") };
}
