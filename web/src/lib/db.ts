import type { Message, Op } from "./types";

/**
 * This device's copy of everything, in IndexedDB. If the browser refuses storage (some private modes),
 * every call quietly does nothing and the app works from memory.
 */
const opened: Promise<IDBDatabase | null> = new Promise((resolve) => {
  try {
    const req = indexedDB.open("noteheim", 1);
    req.onupgradeneeded = () => {
      const db = req.result;
      db.createObjectStore("messages", { keyPath: "id" }).createIndex("created_at", "created_at");
      db.createObjectStore("outbox", { keyPath: "n" });
      db.createObjectStore("uploads"); // file id -> { file, thumb }
      db.createObjectStore("meta");
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = req.onblocked = () => resolve(null);
  } catch {
    resolve(null);
  }
});

type Store = "messages" | "outbox" | "uploads" | "meta";

/** Undefined when it failed. */
async function tx<T>(stores: Store[], mode: IDBTransactionMode, run: (t: IDBTransaction) => IDBRequest<T> | void) {
  const db = await opened;
  if (!db) return undefined;
  return new Promise<T | undefined>((resolve, reject) => {
    const t = db.transaction(stores, mode, { durability: "relaxed" });
    const req = run(t);
    t.oncomplete = () => resolve(req ? req.result : (true as T));
    t.onerror = t.onabort = () => reject(t.error);
  }).catch((e) => {
    console.warn("Local storage failed", e);
    return undefined;
  });
}

/** Stores messages, never replacing a newer version. Tombstones are kept, so an old page can't revive them. False if they couldn't be stored. */
export const saveMessages = async (messages: Message[], meta: Record<string, unknown> = {}) =>
  (await tx(["messages", "meta"], "readwrite", (t) => {
    const store = t.objectStore("messages");
    for (const m of messages) {
      const get = store.get(m.id);
      get.onsuccess = () => {
        if (!get.result || get.result.seq < m.seq!) store.put(m);
      };
    }
    for (const [key, value] of Object.entries(meta)) t.objectStore("meta").put(value, key);
  })) !== undefined;

/** Messages older than `before`, oldest first: everything back to `until`, and up to `limit` older ones. */
export async function messagesBefore(before: number, limit: number, until = before) {
  const older: Message[] = [];
  const near = await tx<Message[]>(["messages"], "readonly", (t) => {
    const index = t.objectStore("messages").index("created_at");
    const req = index.openCursor(IDBKeyRange.upperBound(until, true), "prev");
    req.onsuccess = () => {
      const c = req.result;
      if (!c) return;
      if (!c.value.deleted) older.push(c.value);
      if (older.length < limit) c.continue();
    };
    // At once, because it can be 100,000 of them and a cursor takes much longer.
    if (until < before) return index.getAll(IDBKeyRange.bound(until, before, false, true));
  });
  return older.reverse().concat(Array.isArray(near) ? near.filter((m) => !m.deleted) : []);
}

export const getMessage = (id: string) => tx<Message>(["messages"], "readonly", (t) => t.objectStore("messages").get(id));
/** Oldest first, or undefined when the browser refuses storage. */
export const allMessages = async () =>
  // Sorted here, because reading 100,000 notes through the index takes several times longer.
  (await tx<Message[]>(["messages"], "readonly", (t) => t.objectStore("messages").getAll()))?.sort((a, b) => a.created_at - b.created_at);

export const getMeta = <T>(key: string) => tx<T>(["meta"], "readonly", (t) => t.objectStore("meta").get(key));
export const setMeta = (key: string, value: unknown) =>
  tx(["meta"], "readwrite", (t) => void t.objectStore("meta").put(value, key));

export const allOps = async () => (await tx<Op[]>(["outbox"], "readonly", (t) => t.objectStore("outbox").getAll())) ?? [];
export const putOp = (op: Op) => tx(["outbox"], "readwrite", (t) => void t.objectStore("outbox").put(op));
export const removeOps = (ops: Op[], keepFiles = false) =>
  tx(["outbox", "uploads"], "readwrite", (t) => {
    for (const op of ops) {
      t.objectStore("outbox").delete(op.n);
      if (!keepFiles) for (const f of op.files) t.objectStore("uploads").delete(f.id);
    }
  });

/* Without a server: */

/** Stores the next version of a note, if this is still what comes next. */
export const replaceMessage = async (m: Message) =>
  (
    await tx<Message>(["messages"], "readwrite", (t) => {
      const store = t.objectStore("messages");
      const get = store.get(m.id);
      get.onsuccess = () => get.result?.seq === m.seq! - 1 && store.put(m);
      return get;
    })
  )?.seq === m.seq! - 1;

export const removeMessage = async (m: Message) =>
  (await tx(["messages", "uploads"], "readwrite", (t) => {
    t.objectStore("messages").delete(m.id);
    for (const f of m.files) t.objectStore("uploads").delete(f.id);
  })) !== undefined;

/** Replaces all notes with the changes that create them, in one step, so none can be lost on the way. False if that failed. */
export const toOutbox = async (ops: Op[]) =>
  (await tx(["messages", "meta", "outbox"], "readwrite", (t) => {
    for (const op of ops) t.objectStore("outbox").put(op);
    t.objectStore("messages").clear();
    t.objectStore("meta").clear();
  })) !== undefined;

export interface Upload {
  file: Blob;
  thumb: Blob | null;
}
export const putUpload = (id: string, u: Upload) =>
  tx(["uploads"], "readwrite", (t) => void t.objectStore("uploads").put(u, id));
export const getUpload = (id: string) => tx<Upload>(["uploads"], "readonly", (t) => t.objectStore("uploads").get(id));

export const clear = (stores: Store[] = ["messages", "outbox", "uploads", "meta"]) =>
  tx(stores, "readwrite", (t) => stores.forEach((s) => t.objectStore(s).clear()));
