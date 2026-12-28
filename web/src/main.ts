import "./app.css";
import "./shell.css";

/** A public link. Nothing of the app is loaded there, it is for people who don't use it. */
const [, token] = ("__TAURI__" in window ? null : /^\/s\/(\w+)$/.exec(location.pathname)) ?? [];
if (token) {
  void Promise.all([import("svelte"), import("./ui/Shared.svelte")]).then(([{ mount }, { default: Shared }]) => mount(Shared, { target: document.getElementById("app")!, props: { token } }));
} else {
  void import("./app");
  // A new device needs this too. At the same time is sooner.
  if (!localStorage.getItem("snapshot")) void import("./ui/SignIn.svelte");
}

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
