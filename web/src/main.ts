import { mount } from "svelte";
import "./app.css";
import "./shell.css";
import { isDesktop } from "./lib/api";
import { shell } from "./lib/platform";
import { store } from "./lib/store.svelte";
import App from "./ui/App.svelte";

const target = document.getElementById("app")!;
/** A public link. Nothing of the app starts there, it is for people who don't use it. */
const shared = isDesktop ? null : /^\/s\/(\w+)$/.exec(location.pathname);
if (shared) {
  void import("./ui/Shared.svelte").then(({ default: Shared }) => mount(Shared, { target, props: { token: shared[1] } }));
} else {
  store.boot();
  if (shell) {
    const root = document.documentElement.classList;
    root.add(shell);
    // Like the system's own bars, the one of a window in the background is dimmed.
    addEventListener("focus", () => root.remove("backdrop"));
    addEventListener("blur", () => root.add("backdrop"));
  }
  mount(App, { target });
}
performance.mark("first-render");
// Two frames later the first one has been painted.
if (isDesktop) requestAnimationFrame(() => requestAnimationFrame(() => (window as any).__TAURI__.core.invoke("ready")));

// iOS slides the page up under the keyboard instead of resizing it. Follow the visible part.
const view = window.visualViewport;
if (view && CSS.supports("-webkit-touch-callout", "none")) {
  const fit = () => {
    document.documentElement.style.setProperty("--height", `${view.height}px`);
    document.documentElement.classList.toggle("keyboard", view.height < innerHeight - 100);
    scrollTo(0, 0);
  };
  view.addEventListener("resize", fit);
  view.addEventListener("scroll", fit);
}

if (import.meta.env.PROD && !isDesktop && !shared && "serviceWorker" in navigator) {
  void navigator.serviceWorker.register("/sw.js").then((reg) => {
    // A new version takes over while the app is in the background, never under your hands.
    document.addEventListener("visibilitychange", () => {
      if (!document.hidden) return void reg.update().catch(() => {});
      const draft = localStorage.getItem("draft");
      if (reg.waiting && !draft && !store.outbox.length) {
        navigator.serviceWorker.addEventListener("controllerchange", () => document.hidden && location.reload(), { once: true });
        reg.waiting.postMessage("activate");
      }
    });
  });
}
