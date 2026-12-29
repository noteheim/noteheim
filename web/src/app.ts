import { mount } from "svelte";
import { isDesktop } from "./lib/api";
import { shell } from "./lib/platform";
import { store } from "./lib/store.svelte";
import { ui } from "./lib/ui.svelte";
import App from "./ui/App.svelte";

store.boot();
if (shell) {
  const root = document.documentElement.classList;
  root.add(shell);
  // Like the system's own bars, the one of a window in the background is dimmed.
  addEventListener("focus", () => root.remove("backdrop"));
  addEventListener("blur", () => root.add("backdrop"));
  // The webview's own menu has Refresh and Print. In a text field and on a selection it has Copy and Paste.
  if (shell === "windows") addEventListener("contextmenu", (e) => (e.target as Element).closest("input, textarea, [contenteditable]") || `${getSelection()}` || e.preventDefault());
}
// Without a service worker the parts of an older version may be gone from the server.
addEventListener("vite:preloadError", () => ui.say("Something couldn't be loaded. Open Noteheim again."));
mount(App, { target: document.getElementById("app")! });
performance.mark("first-render");
// Two frames later the first one has been painted.
if (isDesktop) requestAnimationFrame(() => requestAnimationFrame(() => (window as any).__TAURI__.core.invoke("ready")));

if (import.meta.env.PROD && !isDesktop && "serviceWorker" in navigator) {
  void navigator.serviceWorker.register("/sw.js").then((reg) => {
    // A new version takes over while the app is in the background, never under your hands.
    document.addEventListener("visibilitychange", () => {
      if (!document.hidden) return void reg.update().catch(() => {});
      const draft = localStorage.getItem("draft") || localStorage.getItem("edit");
      if (reg.waiting && !draft && !store.outbox.length) {
        navigator.serviceWorker.addEventListener("controllerchange", () => document.hidden && location.reload(), { once: true });
        reg.waiting.postMessage("activate");
      }
    });
  });
}
