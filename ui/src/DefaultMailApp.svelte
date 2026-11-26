<script lang="ts">
  // Settings › Writing: make Tern the app that opens mailto: links.
  import { onMount } from "svelte";
  import { toCommandError } from "./api";
  import { t } from "./i18n.svelte";
  import { defaultMailApp, makeDefaultMailApp, type DefaultAppStatus } from "./updates.svelte";

  let status = $state<DefaultAppStatus | null>(null);
  let busy = $state(false);
  let error = $state<string | null>(null);
  /** Windows: Settings was opened; the user picks Tern there. */
  let opened = $state(false);

  onMount(() => void refresh());

  async function refresh() {
    try {
      status = await defaultMailApp();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function make() {
    busy = true;
    error = null;
    try {
      status = await makeDefaultMailApp();
      if (status.platform === "windows") opened = true;
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }
</script>

<svelte:window onfocus={() => opened && void refresh()} />

{#if status && status.blocked !== "unsupported"}
  <div class="row">
    <span class="label">{t("Mail links")}</span>
    <div class="stack">
      {#if status.isDefault}
        <span class="ok">{t("Tern opens mail links (mailto:) on this computer.")}</span>
      {:else if status.blocked === null}
        <div>
          <button class="secondary" disabled={busy} onclick={make}>{t("Make Tern the default mail app")}</button>
        </div>
      {/if}
      {#if status.blocked === "notInstalled"}
        <span class="muted">
          {status.platform === "windows"
            ? t("Install Tern with its installer to use it for mail links.")
            : t("Install Tern as a package (.deb, .rpm or Flatpak) to use it for mail links. This copy isn't installed, so your system can't start it for links.")}
        </span>
      {:else if status.blocked === "flatpak"}
        <span class="muted">{t("Choose Tern as the mail app in your system settings (Default applications).")}</span>
      {:else if opened && !status.isDefault}
        <span class="muted">{t("In Windows Settings, choose Tern for MAILTO and come back.")}</span>
      {/if}
      {#if error}
        <span class="error" role="alert">{error}</span>
      {/if}
    </div>
  </div>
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
  .stack {
    display: grid;
    gap: 0.35rem;
    min-width: 0;
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .ok {
    color: var(--fg);
  }
  .error {
    color: var(--danger);
  }
</style>
