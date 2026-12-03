<script lang="ts">
  // Settings › System (Android: Settings › Updates): version, automatic checks,
  // "Check now", progress, restart.
  import { onMount } from "svelte";
  import { toCommandError, translateMessage } from "./api";
  import { dateFormat, t } from "./i18n.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import { checkForUpdate, openReleasesPage, restartToUpdate, updates, watchUpdates } from "./updates.svelte";
  import { fileSize } from "./format";

  let error = $state<string | null>(null);
  let showNotes = $state(false);

  onMount(watchUpdates);

  const s = $derived(updates.status);
  const busy = $derived(s?.phase === "checking" || s?.phase === "downloading" || s?.phase === "installing");
  const percent = $derived(s?.total ? Math.min(100, Math.round((s.downloaded / s.total) * 100)) : null);
  const checked = $derived(
    s?.checkedAt ? dateFormat({ day: "numeric", month: "short", hour: "numeric", minute: "2-digit" }).format(new Date(s.checkedAt)) : null,
  );

  async function run(f: () => Promise<void>) {
    error = null;
    try {
      await f();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
</script>

<div class="row">
  <span class="label">{t("Version")}</span>
  <div>Tern {s?.current ?? ""}</div>
</div>

{#if s?.mode === "flatpak"}
  <p class="hint">{t("This copy of Tern is a Flatpak: your software centre or `flatpak update` keeps it up to date.")}</p>
{:else if s}
  <div class="row">
    <span class="label">{t("Updates")}</span>
    <label class="check">
      <input type="checkbox" checked={prefs.value.checkUpdates} onchange={(e) => void updatePrefs({ checkUpdates: e.currentTarget.checked })} />
      {t("Check for updates automatically")}
    </label>
  </div>
  <div class="row">
    <span class="label"></span>
    <div class="stack">
      <div class="actions">
        {#if s.phase === "ready"}
          <button onclick={() => run(restartToUpdate)}>{t("Restart to update")}</button>
        {:else if s.available && s.mode === "announce"}
          <button onclick={() => run(openReleasesPage)}>{t("Download from the website")}</button>
        {:else if s.available && s.mode === "apk"}
          <button onclick={() => run(openReleasesPage)}>{t("Download the update")}</button>
        {:else}
          <button class="secondary" disabled={busy} onclick={() => run(checkForUpdate)}>
            {s.phase === "checking" ? t("Checking…") : t("Check now")}
          </button>
        {/if}
        {#if s.available?.notes}
          <button class="ghost" aria-expanded={showNotes} onclick={() => (showNotes = !showNotes)}>{t("What's new")}</button>
        {/if}
      </div>
      <p class="status" role="status">
        {#if s.phase === "downloading"}
          {percent !== null
            ? t("Downloading version {version}… {percent}%", { version: s.available?.version ?? "", percent })
            : t("Downloading version {version}… {size}", { version: s.available?.version ?? "", size: fileSize(s.downloaded) })}
        {:else if s.phase === "installing"}
          {t("Installing the update…")}
        {:else if s.phase === "ready"}
          {t("Version {version} is ready. It is installed when Tern restarts.", { version: s.available?.version ?? "" })}
        {:else if s.available}
          {t("Version {version} is available.", { version: s.available.version })}
        {:else if s.phase === "failed" && s.error}
          <span class="error">{translateMessage(s.error)}</span>
        {:else if checked}
          {t("Tern is up to date (checked {when}).", { when: checked })}
        {/if}
      </p>
      {#if s.phase === "downloading"}
        <progress max="100" value={percent ?? undefined} aria-label={t("Download progress")}></progress>
      {/if}
      {#if showNotes && s.available?.notes}
        <pre class="notes">{s.available.notes}</pre>
      {/if}
      {#if error}
        <p class="error" role="alert">{error}</p>
      {/if}
    </div>
  </div>
  <p class="hint">
    {t("Tern asks github.com for the newest release; nothing about you or your mail is sent. Updates are signed and checked before they are installed.")}
    {#if s.mode === "announce"}
      {t("This copy can't update itself (it wasn't installed from a package), so new versions are only announced.")}
    {/if}
  </p>
{/if}

<style>
  /* Same layout as the other Settings rows (Settings.svelte). */
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: center;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .label {
    color: var(--fg);
    font-weight: 550;
  }
  .check {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-direction: row-reverse;
    gap: 1.2rem;
    color: var(--muted);
    cursor: pointer;
  }
  .hint {
    color: var(--muted);
    margin: 0.6rem 0;
    font-size: 0.86em;
  }
  .stack {
    display: grid;
    gap: 0.4rem;
    min-width: 0;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }
  .status {
    margin: 0;
    color: var(--muted);
  }
  .error {
    color: var(--danger);
    margin: 0;
  }
  progress {
    width: 100%;
    max-width: 22rem;
    accent-color: var(--accent);
  }
  .notes {
    margin: 0;
    max-height: 14rem;
    overflow: auto;
    white-space: pre-wrap;
    font: inherit;
    font-size: 0.9em;
    padding: 0.6rem 0.8rem;
    border-radius: var(--radius-sm);
    background-color: var(--surface-2);
    border: 1px solid var(--border);
  }
</style>
