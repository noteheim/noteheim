<script lang="ts">
  import { ApiError, SITE } from "../lib/api";

  /**
   * Turnstile, which keeps robots away from sign-ups and passwords. It runs on the website and not here, so the script of somebody
   * else never gets near the key.
   */
  let { resolve, reject }: { resolve: (token: string) => void; reject: (e: unknown) => void } = $props();

  let frame: HTMLIFrameElement;
  const failed = () => reject(new ApiError(0, "The check for robots couldn't be loaded. Check your connection, or an ad blocker."));
  let timer = setTimeout(failed, 20_000);

  function onmessage(e: MessageEvent) {
    if (e.origin !== SITE || e.source !== frame.contentWindow) return;
    clearTimeout(timer); // from now on it may wait for a click
    if (typeof e.data?.human === "string") resolve(e.data.human);
    else if (e.data?.failed) failed();
  }
  $effect(() => () => clearTimeout(timer));
</script>

<svelte:window {onmessage} />
<iframe bind:this={frame} src="{SITE}/human" title="Check that you are a person"></iframe>

<style>
  iframe { width: 300px; height: 66px; border: 0; color-scheme: light dark; }
</style>
