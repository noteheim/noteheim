// The same functions that Tauri gives to the page on the other systems.
(() => {
  const listeners = {};
  window.__native = (name, payload) => listeners[name]?.({ payload });
  window.__TAURI__ = {
    core: {
      async invoke(command, args = {}, options = {}) {
        const raw = args instanceof ArrayBuffer || ArrayBuffer.isView(args);
        const headers = { ...options.headers, "X-Key": "KEY" };
        const res = await fetch(`/ipc/${command}`, { method: "POST", headers, body: raw ? args : JSON.stringify(args) });
        if (!res.ok) throw await res.text();
        return res.headers.get("Content-Type") === "application/json" ? res.json() : res.arrayBuffer();
      },
    },
    event: {
      async listen(name, f) {
        listeners[name] = f; // The page listens again after somebody has signed in, and the older one is gone by then.
        return () => listeners[name] === f && delete listeners[name];
      },
    },
  };
})();
