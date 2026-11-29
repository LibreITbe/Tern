<script lang="ts">
  // "Version X is available": bottom corner of the main window, while an update
  // downloads and when it's ready ("Restart to update"). Dismissed per version.
  import { onMount } from "svelte";
  import { toCommandError } from "./api";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { openReleasesPage, restartToUpdate, updates, watchUpdates } from "./updates.svelte";

  let showNotes = $state(false);
  let error = $state<string | null>(null);

  onMount(watchUpdates);

  const s = $derived(updates.status);
  const version = $derived(s?.available?.version ?? null);
  const shown = $derived(
    !!s &&
      !!version &&
      updates.dismissed !== version &&
      (s.phase === "downloading" || s.phase === "ready" || s.phase === "installing" || ((s.mode === "announce" || s.mode === "apk") && s.phase !== "checking")),
  );
  const percent = $derived(s?.total ? Math.min(100, Math.round((s.downloaded / s.total) * 100)) : null);

  async function act(f: () => Promise<void>) {
    error = null;
    try {
      await f();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
</script>

{#if shown && s && version}
  <aside class="banner" aria-live="polite" aria-label={t("Update")}>
    <div class="top">
      <Icon name="download" size={18} />
      <strong>{t("Version {version} is available", { version })}</strong>
      <button class="ghost tiny" aria-label={t("Later")} title={t("Later")} onclick={() => (updates.dismissed = version)}>✕</button>
    </div>
    {#if s.phase === "downloading"}
      <progress max="100" value={percent ?? undefined} aria-label={t("Download progress")}></progress>
    {/if}
    <div class="actions">
      {#if s.available?.notes}
        <button class="ghost" aria-expanded={showNotes} onclick={() => (showNotes = !showNotes)}>{t("What's new")}</button>
      {/if}
      {#if s.phase === "ready"}
        <button onclick={() => act(restartToUpdate)}>{t("Restart to update")}</button>
      {:else if s.phase === "installing"}
        <span class="muted">{t("Installing the update…")}</span>
      {:else if s.phase === "downloading"}
        <span class="muted">{percent !== null ? t("Downloading… {percent}%", { percent }) : t("Downloading…")}</span>
      {:else}
        <!-- Android: the browser downloads the new APK, Android offers to install it. -->
        <button onclick={() => act(openReleasesPage)}>{s.mode === "apk" ? t("Download the update") : t("Download from the website")}</button>
      {/if}
    </div>
    {#if showNotes && s.available?.notes}
      <pre class="notes">{s.available.notes}</pre>
    {/if}
    {#if error}
      <p class="error" role="alert">{error}</p>
    {/if}
  </aside>
{/if}

<style>
  .banner {
    position: fixed;
    left: 1rem;
    bottom: 1rem;
    z-index: 40;
    display: grid;
    gap: 0.6rem;
    width: min(22rem, calc(100vw - 2rem));
    padding: 0.85rem 1rem;
    border-radius: var(--radius);
    background-color: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  .top {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    color: var(--accent);
  }
  .top strong {
    flex: 1;
    color: var(--fg);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: flex-end;
    gap: 0.5rem;
  }
  /* Phones: above the bottom bar. */
  :global(:root[data-compact]) .banner {
    bottom: calc(var(--safe-bottom, 0px) + 3.7rem + 0.75rem); /* the bottom bar (App .shell.compact) */
    left: 0.75rem;
    width: calc(100vw - 1.5rem);
  }
  .tiny {
    padding: 0.15rem 0.45rem;
    font-size: 0.85em;
  }
  progress {
    width: 100%;
    accent-color: var(--accent);
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .error {
    margin: 0;
    color: var(--danger);
    font-size: 0.9em;
  }
  .notes {
    margin: 0;
    max-height: 12rem;
    overflow: auto;
    white-space: pre-wrap;
    font: inherit;
    font-size: 0.88em;
    padding: 0.5rem 0.7rem;
    border-radius: var(--radius-sm);
    background-color: var(--surface-2);
  }
  @media (prefers-reduced-motion: reduce) {
    .banner {
      animation: none;
    }
  }
</style>
