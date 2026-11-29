<script lang="ts">
  // Android: the app lock (Settings › Reading › Lock). Covers everything until
  // Android's own prompt (fingerprint, face, or the phone's PIN/pattern) says
  // yes: when Tern starts, and when it comes back after `lockAfter` seconds away.
  // While the lock is on, Tern's content is also kept out of recent apps and
  // screenshots. A lock in the page, not encryption: mail stays in the app's
  // storage as before.
  import { onMount } from "svelte";
  import { askUnlock, canLock, setSecure } from "./android.svelte";
  import { t } from "./i18n.svelte";
  import { prefs } from "./prefs.svelte";
  import TernMark from "./TernMark.svelte";

  const enabled = $derived(prefs.value.appLock && canLock());
  // Locked from the start when the lock is on (decided once, at mount).
  let locked = $state(false);
  let prompting = false;
  let hiddenAt = 0;

  async function unlock() {
    if (prompting) return;
    prompting = true;
    try {
      if (await askUnlock(t("Unlock Tern"), t("Use your fingerprint, face or screen lock"))) locked = false;
    } finally {
      prompting = false;
      // The PIN screen hid the page for a moment: that doesn't count as away.
      hiddenAt = 0;
    }
  }

  function onVisibility() {
    if (prompting || !enabled) return;
    if (document.visibilityState === "hidden") {
      hiddenAt = Date.now();
    } else if (hiddenAt && Date.now() - hiddenAt >= prefs.value.lockAfter * 1000) {
      locked = true;
      void unlock();
    }
  }

  onMount(() => {
    if (enabled) {
      locked = true;
      void unlock();
    }
    document.addEventListener("visibilitychange", onVisibility);
    return () => document.removeEventListener("visibilitychange", onVisibility);
  });

  $effect(() => {
    setSecure(enabled);
    if (!enabled) locked = false;
  });
</script>

{#if locked}
  <div class="lock" role="dialog" aria-modal="true" aria-label={t("Tern is locked")}>
    <TernMark tile size={56} />
    <h1>{t("Tern is locked")}</h1>
    <button onclick={() => void unlock()}>{t("Unlock")}</button>
  </div>
{/if}

<style>
  .lock {
    position: fixed;
    inset: 0;
    z-index: 1000;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 1.2rem;
    padding: var(--safe-top, 0px) 1rem var(--safe-bottom, 0px);
    background: var(--surface);
  }
  h1 {
    margin: 0;
    font-size: 1.3rem;
  }
  button {
    min-width: 10rem;
    padding: 0.7rem 1.2rem;
  }
</style>
